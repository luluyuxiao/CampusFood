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
| 早到和重复的超时检查 | `OrderServiceTest`、`CampusFoodIT` | 核对早到检查保留待支付，重复检查只恢复一次资源 |
| Redis 滑动窗口并发 | `CouponRedisIT` | 同一活动同一学生的 20 次并发仅放行 5 次，其他学生和活动有独立窗口，到期可以重试 |
| MySQL 同步发券 | `CouponClaimsMysqlIT` | 30 人抢 5 张，两个会话同时查到本人未领，覆盖唯一键冲突和最后一张。插券后注入失败可回滚库存与券 |
| Broker 暂停与恢复 | `CampusFoodIT` | 暂停真实 RocketMQ，领券仍可同步使用。订单 Outbox 在 Broker 恢复后补发，逾期订单取消，库存和券释放 |
| 发布参数与消费重投 | `RocketPublisherTest`、`MessageConsumersTest` | 检查定时消息沿用原截止时间和业务键、普通通知、事务失败重试、归档提交后 ACK |
| Outbox 批量认领 | `OutboxRelayIT` | 同时启动两个认领事务并锁住最早的一行，其他四行分成互不重复的两批。模拟更新部分行，确认整个认领事务回滚 |
| 发送容量和租约 | `OutboxRelayIT` | 控制发布器回执，验证 1 个核心线程能扩至配置上限 3，另 2 条仍在数据库等待。检查单条失败、退避、拒绝恢复、超时重领、停机等待和过期写回 |
| 发送后丢失确认 | `CampusFoodIT` | 复现过期 SENDING 记录，由真实中继重发同一事件。确认两组再次消费、积分流水仍一条，购买两份的销量仍为两份 |
| 商家待接单与漏推送 | `CampusFoodIT`、`test:pending-orders` | 校验本店计数、最早 20 个超时 ID、员工权限、学生和跨店隔离。Chrome 主动丢弃一笔真实支付推送，核对定期补查、复联、角标、冷却及操作后清理 |
| 失败记录重放 | `CampusFoodIT` | 用已归档订单消息验证本店管理员重放、其他商家及用户拒绝、重复重放拒绝 |
| 一次性取餐 | `OrderMySqlIT`、`CampusFoodIT` | 两名员工并发核销同码，第一笔完成，第二笔返回原回执。错误码、换码、过期和跨店访问均受数据库校验 |
| 热点回源和缓存失效 | `CampusFoodIT` | 12 个详情请求同时冷读，相近范围内仅一次或少量锁等待回源；暂停真实 Redis 后公开菜单继续读 MySQL，提交后的失效记录保留并于恢复后处理 |
| 旧请求慢回填、实时可售 | `CampusFoodIT` | 挂起读到旧价的回填任务，提交改价并处理失效后放行。后续读到新价，停业及下架会拒绝详情访问 |
| WebSocket 鉴权与补拉 | `CampusFoodIT`、浏览器联调 | 付款和催单推送商家，商家状态更新推送用户。主动断开重连后通过 REST 补回状态 |
| 价格、评价与退款统计 | `OrderMySqlIT`、`CampusFoodIT` | 菜品改价保留历史明细，已完成订单可评价，商家可控制可见性，已拒单退款从营业额扣除 |

此前单级限流版本在独立源码副本使用真实 MySQL 8.4 与 Redis 7.4 执行，5 项事务测试和 2 项限流测试全部通过。另在真实 HTTP 入口连续领取 6 次，前 5 次得到同一券 ID，第 6 次返回 429 `COUPON_RATE_LIMITED`，10 秒后重试查回原券。该活动初始 2 张，最终券包 1 张、余量 1。完整验证的命令与执行结果见[开发进度](14-development-progress.md)。商品详情、领券和下单的负载采样见[JMeter 实测报告](11-performance-report.md)。

## 单独验证 Outbox 与商家提醒

```bash
mvn -f backend/pom.xml -Dtest=OutboxRelayIT test
mvn -f backend/pom.xml -Dit.test=CampusFoodIT verify
set -a
. ./.env
set +a
npm --prefix frontend run test:pending-orders
```

前两个命令会使用隔离的 Testcontainers。Outbox 专项使用真实 MySQL 和可控发布器，便于精确控制两个事务、慢发送和异常。CampusFoodIT 使用真实 MySQL、Redis、RocketMQ 和 HTTP 接口。

浏览器验收需要先启动独立演示环境，在 `frontend` 安装 npm 依赖和本机 Chrome。默认访问 `http://localhost:8081`，Vite 可设置 `JOURNEY_WEB_URL`。商家初始应无 PAID 且番茄牛腩饭至少有 2 份。脚本在支付后丢弃第二笔 WS，断网、恢复，再人为延迟一份接单前的摘要，确认它不会覆盖新状态。默认等待两轮提醒。结束后保留一笔制作中、一笔已退款，失败清理只尝试拒绝脚本本次创建且仍为 PAID 的订单。可将 `PENDING_SCREENSHOTS` 指向可写目录保存超时界面。

## 两级限流与售罄标记

2026 年 12 月 13 日执行 `mvn -f backend/pom.xml verify`，6 项单测、39 项集成测试全部通过，无跳过。以下是本次领券专项证据。

| 测试 | 做法与实际结果 |
|---|---|
| `CouponRedisIT` 7 项 | 真实 Redis 7.4。第 6 次用户请求被拒，10 秒键到期后再次放行。40 个账号经两个 Lettuce 连接访问同一活动，额度 7 时放行 7 次。按 Redis 实际放行分数验证任意连续 4 次放行至少相隔 500 ms（窗口限额 3）。两级分别注入错误键类型，均返回 503。 |
| `CouponClaimsMysqlIT` 10 项 | 真实 MySQL 8.4 和 Redis 7.4。30 人抢 5 张，库存 0、持有人 5。两事务先同时读到空，分别用 2 张及 1 张验证唯一键冲突回滚和本人最后一张重试。断言库存非负、实际持券人数与券数一致、总量守恒。 |
| 同一组事务测试中的故障注入 | 插券后抛出异常或外层回滚均未发券、未留标记。标记读写模拟连接异常，MySQL 成功提交且本人可查回原券。真实 Redis 标记缩短至 120 ms 后过期，再次确认售罄会重建。调库存回滚保留标记，提交删除，迟到的旧标记不阻止发券。 |
| 售罄只读校验 | 真实 Mapper 外包一层调用计数。命中后本人收到当前券，其他人收到 409。活动结束后本人查到 USED、其他人收到活动结束，`takeStock` 和 `issue` 调用均为 0。 |

另用两个独立 JVM 共用隔离的 MySQL 和 Redis，分别启用活动限流、活动限流加标记。以下均从真实 HTTP 入口进入，独立于 JMeter 正式场次。

- 活动 8 只有一张券。首次成功后标记剩余 29,977 ms，同进程及跨进程重试均返回券 127，其他人收到 409。本人跨进程累计第 6 次收到用户级 429。
- 活动 9 的 48 个账号各发 5 次。64 个客户端工作线程用 799.25 ms 完成 240 次请求。两台服务分别放行 99、101 次，返回活动级 429 共 40 次。Redis 记录 200 个成员，打分跨度 687 ms。SQL 确认 48 个持有人、48 张券，300 张剩 252 张。前两次校准耗时 1,513.47 和 1,005.33 ms，跨越 1 秒，不能按单个窗口判定。
- 活动 10 的 48 人各向两个进程请求一次，抢最后一张。96 次请求中，94 次售罄，两次 200 对应同一用户的同一张券。MySQL 确认实发 1 张、余量 0。
- 本机记录保存在 `perf/results/coupon-opt-20261213/dual-http.json`。该组验证共用额度和重复请求，不能用 HTTP 200 数代替发券数。[JMeter 正式对照](16-coupon-benchmark.md)使用独立账号。

## 库存流水和下单重试

运行 `npm --prefix frontend run test:stock-ledger` 前，按 [README](../README.md#查一道菜的库存为什么变了) 启动含演示数据的服务。脚本用 Playwright 的 `route.fetch()` 获取真实 HTTP 200 和原订单号，再断开浏览器连接。它从原标签页刷新，用空购物车上的「确认上次提交」按钮重试，逐项比对两次请求的键、请求体和响应订单号。最后另选一道菜重新结算，验证新的购买得到新的键和订单。

`OrderMySqlIT` 使用真实 MySQL 8.0.44 和事务 Outbox，覆盖同键并发提交、同键改商家/券/备注、主动取消与两个超时检查并发、商家拒单、同数字 ID 的菜品和套餐、同员工两次补货，以及在菜单编辑中更改库存。故障用例在独立测试库给流水表临时加 CHECK 约束，由数据库拒绝指定原因的 INSERT，再断言库存、订单、购物车、用户券和消息表的已提交状态。

从浏览器脚本输出取本次菜品、订单号，在 MySQL 执行下列只读查询。用 `order_detail` 数新建验收菜品关联的订单，可以发现意外换键导致的第二笔下单。

```sql
SET @dish_id = 8, @order_id = 5;
SELECT COUNT(DISTINCT order_id) AS orders_for_dish
FROM order_detail WHERE item_type = 'DISH' AND item_id = @dish_id;
SELECT status FROM orders WHERE id = @order_id;
SELECT COUNT(*) AS timeout_tasks FROM message_outbox
WHERE business_id = @order_id AND event_type = 'ORDER_TIMEOUT';
SELECT id, reason, order_effect, delta, stock_after, actor_type, actor_id, order_id
FROM inventory_movement WHERE item_type = 'DISH' AND item_id = @dish_id ORDER BY id;
SELECT order_effect, COUNT(*) AS entries, SUM(delta) AS portions
FROM inventory_movement WHERE order_id = @order_id AND item_type = 'DISH' AND item_id = @dish_id
GROUP BY order_effect;
SELECT stock FROM dish WHERE id = @dish_id;
```

在仓库根目录可用 `docker compose exec mysql mysql -ucampusfood -p campusfood` 连接，输入本地 `.env` 的 `DB_PASSWORD`。按订单汇总应包含一条 RESERVE 合计 −2、一条 RELEASE 合计 +2。四条流水含商品建档和员工盘减，最终余额 97。实测编号及总测试数见[开发进度](14-development-progress.md)。

## 历史验证

旧版在本地 Redis 8.4.0 执行过 120 次并发申请，包括同一身份的 40 次请求和 80 次不同身份的新请求。库存为 4 时得到 4 个预扣，40 次重复请求得到同一编号，并对旧 Stream PEL 及补偿流程执行过核验。该记录对应 Redis Stream / RabbitMQ 异步领券版本。

## 故障覆盖边界

本地验证采用单机 Docker。消费者返回结果的单测覆盖业务失败后的重投和归档，数据库与 HTTP 测试核对最终券、库存和订单状态。跨主机网络分区、Broker 集群选举、数据卷故障与 JVM 在具体 ACK 指令处终止均在本次验证范围之外。
