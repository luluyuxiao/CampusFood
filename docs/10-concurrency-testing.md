# 并发与故障验证

Java 测试由 JUnit 5、Mockito 与 Testcontainers 执行。Docker 可用时运行真实服务集成用例。

```bash
mvn -f backend/pom.xml verify
mvn -f backend/pom.xml verify -Dit.test=CampusFoodIT
mvn -f backend/pom.xml verify -Dit.test=OrderMySqlIT,CouponClaimsMysqlIT,CouponRedisIT
```

| 场景 | 测试入口 | 核对结果 |
|---|---|---|
| 员工会话和权限 | `CampusFoodIT` | STAFF 可以查看本店订单，菜单写入被拒；停用后旧会话和新登录均被拒绝 |
| 有限菜品库存 | `OrderMySqlIT` | 12 个买家争抢 3 份，3 笔订单、库存为 0，9 个失败买家的购物车保留 |
| 重复下单与支付 | `OrderMySqlIT` | 请求键相同返回同一订单，同一订单只有一条支付流水 |
| 支付、超时与取消 | `OrderMySqlIT`、`CampusFoodIT` | 支付和取消在截止处竞争，只有获胜迁移释放资源，重复取消无额外库存和券变动 |
| 取消事务中途失败 | `OrderMySqlIT` | 模拟 Outbox 写入失败，订单、库存和优惠券回滚，扫描任务随后完成取消 |
| 早到和重复的超时检查 | `OrderServiceTest`、`CampusFoodIT` | 早到检查保留待支付，真实 RabbitMQ TTL/DLX 到期后取消 |
| Redis Lua 并发申请 | `CouponRedisIT` | 稳定请求号、有限预扣、Stream PEL 重新认领、幂等补偿 |
| MySQL 最终扣减与重复消息 | `CouponClaimsMysqlIT` | 联合唯一、库存边界和终态幂等；事务中途回滚后同一请求可重送 |
| Broker 停止后领取 | `CampusFoodIT` | 批次使用 RabbitMQ `stop_app` 和 `start_app`，Redis 暂占在恢复后落库 |
| 发布路由与确认 | `CampusFoodIT`、`ConfirmedPublisherTest` | 真 Broker 解绑路由产生 mandatory Return；单测覆盖 Confirm 超时和 TTL 值 |
| 消费 ACK 和重试 | `MessageConsumersTest` | 事务先完成，重试副本确认后 ACK，发布结果不明时保留原消息 |
| DLQ 和人工重放 | `CampusFoodIT` | 实际重试进入 DLQ 并归档，同店管理员重放，其他店与用户被拒，最终只写入一张券 |
| 热点回源和缓存失效 | `CampusFoodIT` | 12 个详情请求同时冷读，相近范围内仅一次或少量锁等待回源；暂停真实 Redis 后公开菜单继续读 MySQL，提交后的失效记录保留并于恢复后处理 |
| Redis 缺席时启动 | 本地独立故障注入 | Redis 端口不可用时公开详情返回 200。启动独立 Redis 后频道订阅恢复，Actuator 返回 UP |
| WebSocket 鉴权与补拉 | `CampusFoodIT`、浏览器联调 | 付款和催单推送商家，商家状态更新推送用户。主动断开重连后通过 REST 补回状态 |
| 价格、评价与退款统计 | `OrderMySqlIT`、`CampusFoodIT` | 菜品改价保留历史明细，已完成订单可评价，商家可控制可见性，已拒单退款从营业额扣除 |

在本地 Redis 8.4.0 额外执行 120 次并发申请，包括同一身份的 40 次请求和 80 次不同身份的新请求。库存为 4 时，恰有 4 个预扣，40 次重复请求得到同一编号。之后用真实 Stream 重新认领未确认事件，并检查错误类型和错误请求身份均无法改变库存。

商品详情、领取和下单的负载采样见 [JMeter 实测报告](11-performance-report.md)。业务并发测试以持久化行和库存作断言，HTTP 延迟、消息吞吐和消费者 ACK 的指标分别记录。

## 故障覆盖边界

真实 Redis/MySQL/RabbitMQ 集成覆盖真实事务回滚、路由失败、Broker 停止、通知断线与重复处理。提交后 ACK 丢失的窗口由消息单测验证调用顺序，真实数据库测试重放同一业务消息验证幂等：没有通过在 ACK 下一条指令前强行终止 JVM 的方式复刻故障。当前验证使用单节点中间件和多个应用连接，未演练跨主机网络分区、节点选举或持久卷损坏。
