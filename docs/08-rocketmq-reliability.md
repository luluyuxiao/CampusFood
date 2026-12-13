# RocketMQ 订单消息与重放

一次下单在 MySQL 中提交订单、明细、库存、锁券和一行 `ORDER_TIMEOUT` Outbox。订单服务读取 MySQL 当前时间，加上支付窗口，将同一个截止值分别写入 `orders.expire_at` 和事件信封的 `executeAt`。支付、接单、备餐完成、核销等状态变更在各自的事务中写普通通知事件。

| 环节 | 实现与验证点 |
| --- | --- |
| 认领待发送任务 | `OutboxRelay` 预留发送许可，用 `FOR UPDATE SKIP LOCKED` 批量认领，写入默认 30 秒的租约并提交，随后由独立发送线程调用 SDK。 |
| 到点检查 | `RocketPublisher` 把 `executeAt` 转为毫秒绝对时间，向上取整以覆盖不足一毫秒的余量，在 DELAY 类型的 `campusfood_order_timeout` 上调用 `setDeliveryTimestamp`。RocketMQ 对已过时的时间戳尽快投递。 |
| 状态通知 | `campusfood_order_events` 是 NORMAL 类型。消费者通过 `OrderSocket.notify` 发布 Redis Pub/Sub，在线实例向用户或商家 WebSocket 推送。重连由页面查询订单详情恢复。 |
| 发送结果 | SDK 同步 `send` 返回成功回执后，租约持有者才标记 `SENT`。发送超时、断线和不可用会保留任务，以指数退避重发，默认 8 次后转 `DEAD`。 |
| 业务消费 | PushConsumer 重新校验事件类型与主题，调用 `OrderService.expire`。只有待支付且数据库时间已到期的订单可以取消并退库存、解锁券。事务成功返回后 SDK 才获得 `SUCCESS`。支付、扫描器和重投都在同一订单行上判断状态。 |

例如 12:00 下单，数据库记录 12:15 到期。中继于 12:03 恢复后仍以 12:15 为投递时刻。重投沿用信封中的事件 ID 作为 RocketMQ key。人工重放消费失败的任务会产生新 Outbox 行，保留原事件 ID 和截止时间。

## 批量认领与自适应扫描

原中继每次锁一行、提交、同步发送并写回，最多做 12 次后固定等待 700 毫秒。新中继每次按可用许可认领一批，工作线程各自等待 SDK 回执。以下默认值是并发和排队的边界，实际吞吐量还取决于数据库、网络和 Broker。

```mermaid
flowchart TD
    A[独立调度器] --> B{有空闲发送许可}
    B -->|否| C[等待工作线程归还许可]
    C --> A
    B -->|是| D[预留许可 上限为批大小]
    D --> E[短事务锁定到期行 SKIP LOCKED]
    E --> F[批量写 SENDING 次数和租约]
    F --> G{更新行数与认领数相等}
    G -->|否| H[回滚并退避]
    H --> A
    G -->|是| I[提交并归还未用许可]
    I --> J{本次是否取满}
    J -->|是| A
    J -->|否| K[空闲等待]
    K --> A
    I --> L[逐条提交到发送池]
    L -->|接受| M[事务外同步 send]
    L -->|拒绝| N[凭令牌恢复原次数和待重试状态]
    M --> O[凭令牌写回 SENT 或重试或 DEAD]
    N --> P[归还许可]
    O --> P
    P --> C
```

### 容量与事务

1. 单实例由 `scheduled` 保护，只允许一个扫描任务等待或执行。专用调度池的另一个线程可执行低频监控采样。扫描和发送均独立于心跳、缓存维护及订单过期扫描。
2. `Semaphore` 总许可数等于最大发送线程数，默认 8。预留量为批大小与空闲许可数的较小者。用独立 READ COMMITTED 事务按 `relay_active=1` 和数据库到期时间过滤，按 `next_attempt_at,id` 有序锁行。其他实例可跳过锁住的行。V8 的联合索引避免跨两种状态合并排序，排除历史领券、已发送及已失败任务。
3. `OutboxMapper.lease` 按本批主键一次更新 SENDING、尝试次数、UUID 令牌及租约到期时间。更新行数不符则整批回滚。每批使用一个随机令牌，单行的所有权由任务 ID 和本批令牌共同确定。提交后立即归还没用上的许可。
4. 每条任务交给独立的 `ThreadPoolExecutor`，复用同一 `RocketPublisher` 和 Producer。默认常驻核心线程上限 4，最多 8，额外线程空闲 60 秒可回收。普通线程池先排队再扩容，这里在已有线程数小于预留任务数时让队列拒绝入队，触发增开工作线程。容量 16 的有界队列用于线程交接，**不会额外换来 16 条租约**。使用 `AbortPolicy`，扫描线程不代发。
5. 工作线程完成发送及状态写回后归还许可。取满一批且还有容量就继续扫描，满载后由释放许可的工作线程唤醒。空查或取不足一批默认等待 500 毫秒。发送或数据库持续故障时实例扫描从 500 毫秒逐步退避至 8 秒，同一等待期内失败只增加一次退避。发送成功后重置连续失败计数。单行重试仍按 2、4、8 秒等指数递增，最长 256 秒，默认第 8 次耗尽。

### 失败边界

| 故障 | 恢复方式 |
|---|---|
| 认领后进程退出 | SENDING 的 `next_attempt_at` 即租约期限，到期后与 PENDING 一起进入可领范围 |
| 发送成功但确认前退出，或发送超时且 Broker 可能已接收 | 保留原业务事件 ID，允许重复投递。消费端按订单与业务状态实现幂等。超时消息保留原 `executeAt`，定向任务保留原组 |
| 老工作线程晚于新租约返回 | 所有完成、失败、拒绝释放语句均校验 ID、SENDING 和令牌。更新零行计为 stale，原线程不能覆盖其他实例的结果 |
| 第 8 次认领后失联 | 恢复时标 DEAD，提示结果未知，先对账再决定重放。不会自动发出第 9 次 |
| 已认领但执行器拒绝 | 按令牌恢复 PENDING 和原次数，1 秒后允许重领。释放写库失败仍有租约到期机制 |
| 正常停机 | 先停止扫描，最多等 6 秒，再给已提交的发送任务 10 秒。强制停池时只释放尚未启动的任务。运行中结果未知的任务按原租约恢复 |

### Micrometer 指标

访问 `/actuator/metrics`，按名称查看下列指标。默认每 15 秒执行一次聚合，采样异常时保留上一份快照。读取 Gauge 不会触发 SQL。数据库指标是同一库的总量，多实例监控时避免重复求和，发送和线程池指标按进程分别记录。

| 名称，统一前缀 `campusfood.outbox.` | 含义 |
|---|---|
| `pending`、`sending` | 未发任务与租约中任务数，均排除历史领券消息 |
| `due` | 已到期的 PENDING 与租约已过期的 SENDING 数 |
| `oldest.seconds` | 活跃任务中最早创建时间距数据库当前时间的秒数，包括退避和发送中的任务。空集合为 0 |
| `relay` | 按 result 记录 sent 成功写回、failed 发送异常、retry 已安排重试、dead 终止、stale 令牌失效。一条发送异常可同时计入 failed 和 retry |
| `send` | Timer，记录每次调用发布器的耗时，包括异常返回。数据库等待单独发生 |
| `pool.active`、`pool.queued`、`pool.reserved` | 活跃线程、队列长度和已预留发送许可数 |
| `pool.rejected` | 执行器最终拒绝提交的次数，扩容时正常的队列交接不计入 |

```bash
curl -fsS http://127.0.0.1:8080/actuator/metrics/campusfood.outbox.due
curl -fsS 'http://127.0.0.1:8080/actuator/metrics/campusfood.outbox.relay?tag=result:sent'
curl -fsS http://127.0.0.1:8080/actuator/metrics/campusfood.outbox.send
```

若 due 和最老等待时间持续增加，先检查发送时长、失败和重试，再核对 Broker 连接与数据库写回。若 stale 持续增加，排查网络超时、JVM 停顿、数据库连接等待和租约设置。配置见[部署指南](12-deployment-guide.md#从-v6-升级订单提醒与消息投递)。

## 一条订单事件，三个独立消费组

| 组名 | 订阅 | 处理逻辑 |
|---|---|---|
| `campusfood_order_consumers` | 普通订单事件和定时主题的全部 Tag | 到期检查，或核对订单并推送最新状态 |
| `campusfood_points_consumers` | 普通主题，Tag 为 NEW_ORDER 或 ORDER_UPDATED | 核对支付流水，记录积分收入和退款扣回 |
| `campusfood_sales_consumers` | 同上 | 更新订单统计状态、原支付日净额、有效支付单量和各 SKU 销量 |

`MessageConsumers.connect` 分别注册 PushConsumer，连接失败的组独立重试建连。普通消息使用事件类型作 Tag。两个新组再通过 `Events.affectsSettlement()` 筛选 NEW_ORDER + PAID 和 ORDER_UPDATED + CANCELLED。未支付取消没有支付流水，两组都跳过。各组分别提交消费结果，支付事务只写一次 NEW_ORDER。详见[支付、退款和乱序处理](17-payment-events.md)。

## 消费失败处理

消费者在 Spring 事务代理成功返回后确认业务处理。失败返回 `FAILURE` 触发本组重投。有效业务消息第 5 次仍失败，`OutboxService.recordDead` 用独立事务记录原信封、商家、消费者组、尝试次数和脱敏原因。归档提交成功后才确认。归档写入失败继续请求重试。每组配置 16 次 Broker 重试，超过预算或无法解析归属的消息最终进入该组的 Broker 死信队列，需运维检查。可用 `campusfood.rocket.consume` 的 `group` 和 `result=processed/archived` 标签区分各组处理情况。

归档主键由 Outbox 任务 ID 与组名派生。原订单组沿用旧的 `rocket:<任务ID>` 命名空间，新组使用 `rocket:<组名>:<任务ID>`。同一组重投确认丢失时只保留一条归档，积分组和销售组同时失败可以分别修复。重放会产生新任务 ID，让再次失败有独立的归档记录。

管理员进入本店「消息补偿」选择「失败待补偿」，先修复故障，再根据环节操作。

- **发送失败**。管理员重新投递原任务，重置尝试次数并保留原目标范围。
- **消费失败**。点击「仅重放本组」。服务锁定本店尚未重放的归档，将 `consumer_group` 复制到新 Outbox 的 `target_group`，在同一事务内记录重放时间和新任务 ID。发布器保留事件 ID 并设置 `targetGroup` 消息属性。订阅同一主题的其他组可能收到消息，校验后直接跳过，避免再次推送或计账。
- **核对结果**。`SENT` 表示 Broker 已确认接收。继续查业务表和该组的新归档，确认处理结果。旧版优惠券消息保留在历史表中，切换前用旧版本对账完毕。[旧版领券切换步骤](06-coupon-seckill.md)

## 本地部署与故障验证

单节点使用 Apache RocketMQ 5.3.3 NameServer、Broker 和独立的 gRPC Proxy。Proxy 使用 CLUSTER 模式，路由保留客户端访问的主机与映射端口，供 Compose 网络和本机 IDEA 共用。`deploy/rocketmq/init.sh` 设置两个主题的消息类型与队列数，并配置上述三个消费组。数据库逾期扫描独立运行。应用可在 Broker 不可用时受理订单并累积待投递记录，连接恢复后，消费者会重新订阅，Outbox 重试按原截止时间投递。[部署命令](12-deployment-guide.md) · [RocketMQ 定时消息](https://rocketmq.apache.org/docs/featureBehavior/02delaymessage/)

```bash
mvn -f backend/pom.xml -Dtest=RocketPublisherTest,MessageConsumersTest test
mvn -f backend/pom.xml -Dit.test=CampusFoodIT verify
```

手工验证时，先运行 `docker compose pause rocketmq-broker`，创建待支付订单，记录 `orders.expire_at` 和同一订单的 `message_outbox.payload`。执行 `docker compose unpause rocketmq-broker`，检查同一 Outbox 行变为 `SENT`，订单到期仅恢复一份库存和相应券状态。超时消息和数据库扫描均有机会关单，可结合测试中的扫描间隔和消息消费指标观察具体执行路径。

## Broker 暂停与恢复实测

2026 年 12 月 13 日在独立 Compose 环境，用项目的 `RocketPublisher` 和真实 PushConsumer 检查投递时间。暂停 Broker 后发送超时，在 `finally` 中恢复 Broker，再用同一事件 ID 和原截止时间补发。重发时距离原截止还有 17,851 ms，消费者于原截止之后 924 ms 收到事件。同一轮另发一条已经逾期的超时事件，18 ms 后收到。这两个时间统计到消费者回调入口。订单状态、库存和锁券的事务断言在 `CampusFoodIT` 中执行。
