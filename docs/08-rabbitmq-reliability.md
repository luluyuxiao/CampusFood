# RabbitMQ 与可靠消息

CampusFood 通过消息发送订单超时检查和订单状态通知，并异步发放优惠券。订单的事件意图写在 MySQL 本地消息表，优惠券的准入事件写在 Redis Stream。延迟检查和消费者重试使用 TTL 及死信交换机。

## 从事务到消费

```mermaid
sequenceDiagram
    participant S as 订单事务
    participant D as MySQL
    participant P as OutboxRelay
    participant B as RabbitMQ
    participant C as MessageConsumers
    S->>D: 业务状态与 outbox 一起提交
    P->>D: FOR UPDATE SKIP LOCKED 认领
    D-->>P: 30 秒租约
    P->>B: 发送持久化消息并等待确认
    alt Confirm 成功且未收到 Return
        P->>D: 用租约令牌标记 SENT
    else Confirm / Return 失败或超时
        P->>D: 退避或标记 DEAD
    end
    B->>C: 投递通知或超时检查
    C->>D: 重新验证并执行对应事务
    D-->>C: 提交结果
    C->>B: 手动 ACK
```

| 代码入口 | 职责 |
| --- | --- |
| `OutboxService.orderTimeout`、`orderNotification` | 强制加入调用方的事务，为业务提交保存事件 |
| `OutboxMapper`、`OutboxRelay.dispatch` | 到期批次、并发认领、退避、状态更新 |
| `RabbitRoutes`、`RabbitTopology` | durable 交换机、quorum 队列及 TTL、死信路由 |
| `ConfirmedPublisher` | 按发送尝试关联 Confirm，检查 mandatory Return |
| `MessageConsumers.handle`、`archiveFailure` | 消费、重试、死信归档及事务提交后 ACK |
| `OutboxController` | 仅管理员在本商家查看、重放失败投递 |

## 数据结构与时序

`message_outbox` 保存任务 ID、业务 ID、商家 ID、事件类型、JSON、尝试次数、下次尝试时间、当前状态和租约令牌。`(status, next_attempt_at, id)` 供中继筛选到期状态，`(merchant_id, created_at, id)` 支持管理页定位商家最近消息。超时事件在订单提交后尽快发布，由发送时的 `expire_at - now` 计算消息 TTL。超过截止时间的事件直接投递至检查队列。

`message_dead_letter` 保存可校验路由的死信。死信主键是一次发布的代号，消费者重试沿用该代号。管理列表按商家及是否已重放查询。原订单和 coupon 的消息 ID 保存在消息体内，重放时继续使用原 ID，业务层才能识别重复。

| 路径 | 队列与策略 |
| --- | --- |
| 订单延迟检查 | `campusfood.order.delay` 存储携带剩余时间 TTL 的消息，死信转到 `campusfood.order.timeout` |
| 实时通知 | `campusfood.order.notify`，消费后调用 Redis Pub/Sub 广播 |
| 优惠券发放 | `campusfood.coupon.claim`，以请求号控制事务幂等 |
| 消费重试 | 每种业务各有固定 1.5 秒 TTL 的重试队列，死信返回原处理队列 |
| 出错归档 | `campusfood.failed`，可识别消息先持久化归档，格式无效的消息进入 `campusfood.failed.invalid` |

通用监听容器配置 2 至 4 个消费进程，Prefetch 为 12，归档监听单独使用一个消费进程。默认中继最多尝试 8 次，按指数退避。消费异常最多再重试 4 次。Quorum 队列以 `at-least-once` 死信转发，配合 `reject-publish` 的溢出策略。此部署依赖 RabbitMQ 版本对相关队列声明的支持。[RabbitMQ quorum 队列文档](https://www.rabbitmq.com/docs/quorum-queues)

## 故障及并发

- 两个中继实例同时扫描时，短事务用 `SKIP LOCKED` 获得不同的记录。投递网络调用在事务外。租约到期后另一个实例可接管；旧实例的迟到确认因令牌变化而不能覆盖新状态。
- 设置 mandatory 和关联确认后，同一次发布可能同时收到 Broker ACK 和 `NO_ROUTE`。中继要检查 Return 后才标记发送成功。Confirm 超时属于未知结果，任务保留并允许重发。应用后续可能消费到相同事件。[Spring AMQP 关联确认文档](https://docs.spring.io/spring-amqp/reference/3.2/amqp/template.html)
- 消费失败先向重试队列发布副本，收到确认后再确认原投递，副本发送结果不明时重新入队原消息。两份消息都可能到达。订单以状态条件更新控制副作用，优惠券以数据库请求号和唯一键去重，实时通知携带稳定事件 ID 供前端去重与补拉。
- 重试耗尽后，Broker 将投递转入死信归档。归档在数据库提交后 ACK，数据库不可用时保留消息并退避。管理员在本商家的消息补偿页面刷新，选择 `DEAD`，点击重试。生产失败的 outbox 行会回到待投递状态。消费失败的归档会新建待投递任务并原子标记已重放。消息体仍保留原业务 ID 和事件 ID。
- 订单超时消费者会重新核验订单及数据库截止时间。如果先收到支付、重复收到过期检查或消息过早到达，由条件更新或可靠扫描处理。即使 Broker 延迟很久，索引驱动的扫描也能完成取消及库存恢复。
- 通知已发布或归档可查，都无法证明浏览器已经接收。实时消息是更新提示，掉线和延迟通过 HTTP 补拉收敛。

## 选择与边界

直接在订单事务中发布需要在数据库锁上等待 Broker，且两个组件的提交结论无法绑定。本地消息表把业务状态和待发送意图统一到数据库提交，代价是持久化存储、扫描和少量延迟。数据库轮询执行所有超时单也可支撑该业务，保留 RabbitMQ TTL 路径能将大部分超时触发交给异步队列，扫描负责兜底。延迟插件可直接指定投递时刻，但增加了插件部署依赖。

单个 TTL 队列中，后到的短 TTL 消息可能排在前面的长 TTL 消息之后。扫描确保业务状态最终按数据库截止时间检查。消息队列和本地归档要监控积压量并按使用周期定制归档及清理策略。单节点 Compose 的 quorum 队列只有一个副本，节点磁盘灾难需要额外备份或独立节点。publisher confirm 和 consumer ACK 提供的是至少一次处理路径，需要幂等业务事务。

## 面试问题

**为什么发送成功却还需要本地消息表？** 业务提交后应用可能在调用 Broker 前重启。待发送意图和业务一同提交，中继可以在重启后继续投递。

**重复点击下单、重复 Broker 消息、相同事件重复执行有什么区别？** HTTP 幂等键合并同一次业务提交。Broker 重投产生的消息使用稳定事件号。库存和券的事务以订单或领取结果的状态保证同一业务动作只生效一次。

**如何恢复数据库提交成功但没有 ACK 的消息？** Broker 重新投递。消费者重新检查结果行或订单状态，已完成的动作立即结束，再尝试 ACK。

**消息一直失败怎么处理？** 达到上限的发布任务和消费归档都显示为 `DEAD`。管理员排除故障后可按商家范围重放。领取请求依赖最终事务结果，故障期间不会盲目退回 Redis 暂占。
