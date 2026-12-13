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

## 消费失败处理

消费者返回 `FAILURE` 触发 Broker 重投。有效业务消息第 5 次处理仍失败时，消费者先将事件、商家和尝试次数写入 `message_dead_letter`，事务提交后确认。归档使用由当前 Outbox 行 ID 派生的唯一键，确认丢失后重复归档只会保留一条。归档写入失败会继续请求 Broker 重试。消费者组配置 16 次重试，超过 Broker 重试预算或无法解析归属的消息最终进入该组的 Broker 死信队列，需运维检查。

在商家后台「消息补偿」查看 `DEAD`。管理员重放发送失败任务时会重置本商家的任务。对于消费归档，服务锁定本商家的待重放行，在同一事务内插入新的 Outbox 行并记录重放时间。旧版优惠券消息保留在历史表中，切换前用旧版本对账完毕。[旧版领券切换步骤](06-coupon-seckill.md)

## 本地部署与故障验证

单节点使用 Apache RocketMQ 5.3.3 NameServer、Broker 和独立的 gRPC Proxy。Proxy 使用 CLUSTER 模式，路由保留客户端访问的主机与映射端口，供 Compose 网络和本机 IDEA 共用。初始化脚本设置两个主题的消息类型与队列数，并创建 `campusfood_order_consumers` 消费组。数据库逾期扫描独立运行。应用可在 Broker 不可用时受理订单并累积待投递记录，连接恢复后，消费者会重新订阅，Outbox 重试按原截止时间投递。[部署命令](12-deployment-guide.md) · [RocketMQ 定时消息](https://rocketmq.apache.org/docs/featureBehavior/02delaymessage/)

```bash
mvn -f backend/pom.xml -Dtest=RocketPublisherTest,MessageConsumersTest test
mvn -f backend/pom.xml -Dit.test=CampusFoodIT verify
```

手工验证时，先运行 `docker compose pause rocketmq-broker`，创建待支付订单，记录 `orders.expire_at` 和同一订单的 `message_outbox.payload`。执行 `docker compose unpause rocketmq-broker`，检查同一 Outbox 行变为 `SENT`，订单到期仅恢复一份库存和相应券状态。超时消息和数据库扫描均有机会关单，可结合测试中的扫描间隔和消息消费指标观察具体执行路径。

## Broker 暂停与恢复实测

2026 年 12 月 13 日在独立 Compose 环境，用项目的 `RocketPublisher` 和真实 PushConsumer 检查投递时间。暂停 Broker 后发送超时，在 `finally` 中恢复 Broker，再用同一事件 ID 和原截止时间补发。重发时距离原截止还有 17,851 ms，消费者于原截止之后 924 ms 收到事件。同一轮另发一条已经逾期的超时事件，18 ms 后收到。这两个时间统计到消费者回调入口。订单状态、库存和锁券的事务断言在 `CampusFoodIT` 中执行。
