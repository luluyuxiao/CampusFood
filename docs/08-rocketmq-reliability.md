# RocketMQ 订单消息与重放

一次下单在 MySQL 中提交订单、明细、库存、锁券和一行 `ORDER_TIMEOUT` Outbox。订单服务读取 MySQL 当前时间，加上支付窗口，将同一个截止值分别写入 `orders.expire_at` 和事件信封的 `executeAt`。支付、接单、备餐完成、核销等状态变更在各自的事务中写普通通知事件。

| 环节 | 实现与验证点 |
| --- | --- |
| 认领待发送任务 | `OutboxRelay` 用 `FOR UPDATE SKIP LOCKED` 认领，写 30 秒租约并提交，随后调用 SDK。标记结果时检查租约令牌。 |
| 到点检查 | `RocketPublisher` 把 `executeAt` 转为毫秒绝对时间，向上取整以覆盖不足一毫秒的余量，在 DELAY 类型的 `campusfood_order_timeout` 上调用 `setDeliveryTimestamp`。RocketMQ 对已过时的时间戳尽快投递。 |
| 状态通知 | `campusfood_order_events` 是 NORMAL 类型。消费者通过 `OrderSocket.notify` 发布 Redis Pub/Sub，在线实例向用户或商家 WebSocket 推送。重连由页面查询订单详情恢复。 |
| 发送结果 | SDK 同步 `send` 返回成功回执后，租约持有者才标记 `SENT`。发送超时、断线和不可用会保留任务，以指数退避重发，默认 8 次后转 `DEAD`。 |
| 业务消费 | PushConsumer 重新校验事件类型与主题，调用 `OrderService.expire`。只有待支付且数据库时间已到期的订单可以取消并退库存、解锁券。事务成功返回后 SDK 才获得 `SUCCESS`。支付、扫描器和重投都在同一订单行上判断状态。 |

例如 12:00 下单，数据库记录 12:15 到期。中继于 12:03 恢复后仍以 12:15 为投递时刻。重投沿用信封中的事件 ID 作为 RocketMQ key。人工重放消费失败的任务会产生新 Outbox 行，保留原事件 ID 和截止时间。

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
