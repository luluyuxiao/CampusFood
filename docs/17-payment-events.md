# 支付成功后的异步处理

一份番茄牛腩饭 22.80 元，买两份，用券减 5 元，支付流水记 40.60 元。用户应得 40 分，商家净营业额加 40.60 元，有效支付订单加 1，番茄牛腩饭销量加 2。若商家拒单，这笔订单对四个数字的净贡献都应为零。下面沿用这个例子说明数据如何落库，以及消息延迟、重复或失败时如何核对。

## 1. 支付的提交边界

```mermaid
sequenceDiagram
    participant U as 学生
    participant O as OrderService
    participant D as MySQL
    participant R as OutboxRelay
    participant B as RocketMQ
    participant N as 订单组
    participant P as 积分组
    participant S as 销售组
    U->>O: POST /api/orders/{id}/pay
    O->>D: 锁订单，检查归属、状态、支付截止时间
    O->>D: PAID、支付流水、用券、NEW_ORDER 一起提交
    O-->>U: 返回已支付订单
    R->>D: 认领任务并提交租约
    R->>B: 事务外发送一条 NEW_ORDER
    B-->>R: 发送回执
    R->>D: 凭租约令牌确认 SENT
    par 订单通知
        B->>N: NEW_ORDER
        N->>D: 核对归属和当前状态
        N-->>U: Redis Pub/Sub 转发至 WebSocket
    and 积分
        B->>P: NEW_ORDER
        P->>D: 独立事务写 PAYMENT +40
    and 销售
        B->>S: NEW_ORDER
        S->>D: 独立事务写 COUNTED 和两张日汇总
        S->>S: 提交后使对应日期的热销榜失效
    end
```

- `OrderService.pay` 在本地事务中锁定本人的订单。条件更新使用 MySQL 当前时间复核截止点。支付流水来自订单实付字段，若有锁定券同时核销。通过 `OutboxService.orderNotification` 写一行 NEW_ORDER + PAID。任一步失败都回滚。重复回调读到已有 `paid_at` 就返回现状，包括之后已退款的订单。
- 事务提交后，HTTP 可以返回。中继与 HTTP 响应在网络上的先后顺序不固定。支付成功只承诺订单、支付流水、用券和本地消息已持久化。积分、统计和设备提醒各自稍后可见。
- `OutboxRelay.scan` 预留发送容量后调用 `claim`，以 `FOR UPDATE SKIP LOCKED` 批量认领并写入默认 30 秒的租约。事务提交后由独立线程调用 `RocketPublisher.publish`，收到回执再带租约令牌标为 SENT。失联时原事件可重发，指数退避，默认第 8 次耗尽后进入 DEAD。故障发生在发送成功与标记之间时可能重复投递。[批量投递和租约恢复](08-rocketmq-reliability.md)

## 2. 一个普通主题的三份订阅

| 消费者组 | 订阅范围 | 调用路径 |
|---|---|---|
| `campusfood_order_consumers` | 普通主题全部 Tag 和 `campusfood_order_timeout` 定时主题 | `MessageConsumers.handleOrder` → `OrderService.get` → `OrderSocket.notify`，超时走 `OrderService.expire` |
| `campusfood_points_consumers` | 普通主题的 NEW_ORDER、ORDER_UPDATED | `PointsService.reconcile` → `PaymentLookup.lock` → `PointsMapper.append` |
| `campusfood_sales_consumers` | 同积分组 | `SalesService.reconcile` → `PaymentLookup.lock` → `SalesMapper` → 提交后 `RankingService.invalidate` |

普通主题沿用 `campusfood_order_events`。每笔支付只发布同一个事件，每个组有自己的消费进度和重试。新增两组再按 `Events.affectsSettlement()` 过滤状态，只处理 NEW_ORDER + PAID 和 ORDER_UPDATED + CANCELLED。接单、备餐、核销、催单都不会增加收入。超时主题只有订单组订阅。

通知组取最新状态，过时的新单改发状态更新。Redis Pub/Sub 将消息路由到各实例的本地连接。支付成功通知商家和下单用户的在线设备。浏览器按事件 ID 去重，支付接口和推送按订单号共享提示记录，弹窗前再查订单。补查和重连细节见[订单实时通信](09-websocket.md)。

## 3. 用支付事实处理乱序

两个记账组各自在自己的 Spring 事务内调用 `PaymentLookup.lock`。它要求调用方已有事务，先按订单、用户和商家锁定 `orders`，再锁 `payment_record`。锁序与支付、拒单一致。同一笔订单的两个组可能短暂等待同一行，但事务提交和重试互相独立。金额、支付时间、订单状态和退款时间不匹配时抛异常交给本组重试。

事件只提供查哪笔订单的线索。支付后即使已经取餐，流水仍为 SUCCEEDED，仍应正常记账。CANCELLED 可能来自未支付取消，也可能代表已全额退款。

| 当前数据库事实 | 积分组在一个事务内的动作 | 销售组在一个事务内的动作 |
|---|---|---|
| 未付款取消或超时，无流水 | 跳过 | 跳过 |
| SUCCEEDED，首次处理 | 写 PAYMENT +40 | 插入 COUNTED，日净额 +40.60、单量 +1、销量 +2 |
| SUCCEEDED，已记过账 | 同一订单与原因命中唯一键，保留原记录 | COUNTED 保持不变 |
| REFUNDED，之前已记账 | 保留 PAYMENT，插入 REFUND −40 | COUNTED 条件更新为 REFUNDED，冲回原支付日的金额、单量和份数 |
| REFUNDED，第一次收到相关事件 | 同事务补齐 +40 和 −40，外部看不到临时加分 | 直接插入 REFUNDED 终态，原本没有累计，无需冲减 |
| 重复退款、退款后迟到的旧支付或更换 ID 的重放 | 不再产生新流水 | REFUNDED 终态不再变化 |

商家在 PAID 状态拒单时，`OrderService.transition` 同一事务完成取消、恢复库存和库存流水、退回优惠券、更新支付流水为 REFUNDED 并写 ORDER_UPDATED + CANCELLED。积分和销售按照上表跟进。当前业务只支持整单全额退款，不涉及分次退或部分退。

## 4. 积分和销售的计算方式

**积分**。以 `payment_record.amount` 的 BigDecimal 值向下取整，每实付满 1 元得 1 分。优惠抵扣部分没有计入实付。不满 1 元不写零分流水。扣回使用相同计算规则的相反数。流水时间取支付或退款的实际时间。查询时 `SUM(delta)` 计算全部余额，另取最近 20 条展示，二者在同一个只读事务中完成。

**销售**。金额使用 Java BigDecimal 和 MySQL DECIMAL。支付时间按 UTC 保存，换算为 Asia/Shanghai 营业日。12 月 13 日支付、14 日拒单，冲减 13 日的数据，失效的也只有该商家 13 日的榜单。套餐按独立 SKU 计量，不再次累计套餐内菜品。

1. 锁订单统计记录，确认金额、商家、原支付日一致。
2. 首次有效支付写 COUNTED，通过 `INSERT ... ON DUPLICATE KEY UPDATE` 增加店铺日净额与单量。
3. 从不可变的 `order_detail` 按商品类型和 ID 的固定顺序读取，逐个增加实际购买份数。退款只允许 COUNTED → REFUNDED 一次。扣减 SQL 还检查原金额、单量与各商品份数足够。
4. 缺明细、更新行数异常、某个 SKU 写入失败都会回滚整个销售事务。其他组已提交的数据保持不变。销售事务成功才执行失效回调。

今日经营读同一 MySQL 快照中的日汇总。原 `MerchantStatsService.get` 保留近 7、14、30 日实时聚合，按订单创建日数创建单和其中已完成单，按支付日算净营业额。今天创建但未付款的订单不计入有效支付量。消费存在延迟时，两套查询会短暂不同。

## 5. 今日热销榜

`RankingController.ranking` → `RankingService.today` → `RankingCache.top`。以数据库时钟确定上海的今天。示例键 `cf:ranking:daily:8:20261213`，成员 `DISH:101` 或 `SETMEAL:101`，分数为该商家的当日有效份数。MySQL 保留权威销量，Redis 只缓存计算结果。

- 先确认商家营业。用带分数的倒序范围查询取前 10。同分按成员字符串逆字典序，数据库回源时 Java 使用相同规则。按店铺和商品类型批量查询现价、图片、库存和上架状态。下架或不存在的商品被过滤，有空位时从后续排名补齐。商家后台能看到仍存在的下架商品。
- 未命中时尝试获取按键的 Redisson 锁，最多等 200 毫秒，锁内再次查缓存。锁忙的请求复查后可只读 MySQL。Redis 读取不可用时也回源 `merchant_daily_item_sales`。降级范围是排行榜查询，系统登录会话等仍依赖 Redis。
- 持锁者在查询汇总前给同槽临时键写入 10 秒随机令牌。Lua 校验令牌后构造临时 ZSet、设置 90 秒 TTL，最后用 RENAME 原子替换正式键。无销量时用零分 `~` 表示空榜，页面不展示占位符。
- 销售事务 `afterCommit` 同时删除正式键与临时键。若退款在旧查询回填前提交并成功失效，旧令牌已失效，慢查询不能覆盖后续榜单。失效失败会记日志，已有缓存由 TTL 淘汰。没有同时在 Redis 执行销量累加，重试不会导致重复加分。

## 6. 失败隔离与人工重放

区分三种标识可以解释为何一次支付不会重复入账。

| 标识 | 用途 |
|---|---|
| `Events.id` | RocketMQ key 和推送事件 ID。网络重投、人工重放保留此值 |
| Outbox 任务 ID 与消费组 | 标识某轮投递中哪一组失败。归档主键由两者派生，同一任务的两组故障互不覆盖 |
| 订单 ID 与业务状态 | 积分用订单和原因去重，销售用订单主键及状态去重。更换消息 ID 也不影响账目 |

`MessageConsumers.handle` 通过 Spring 代理调用独立事务方法。成功提交后才向 Broker 确认。有效事件第 5 次仍失败时，另开事务保存 `message_dead_letter`，写入失败则继续要求重投。无法解析的消息或归档一直失败时由 Broker 重试预算和组级死信队列兜底。

例如积分组故障时销售组仍可计入一笔订单。修复原因后，管理员进入「消息补偿」，按订单号和组名查找，选择「仅重放本组」。`OutboxService.retry` 锁定本店未重放的归档，复制原信封和组名到新任务，并在同一事务记录重放时间和新任务 ID。发布器设置 `targetGroup`，其他组在业务处理前跳过。管理员不能通过请求指定其他组或商家。发送成功仅说明 Broker 已接收，最终要核对积分流水或销售记录。详见[重试与归档](08-rocketmq-reliability.md)。

## 7. 数据表、升级与复核

| 表 | 关键约束或索引 |
|---|---|
| `points_ledger` | `UNIQUE(order_id,reason)`，`(user_id,created_at DESC,id DESC)`，原因与正负号检查 |
| `sales_order_record` | 主键 `order_id`，索引 `(merchant_id,sales_date,status)`，金额和统计状态检查 |
| `merchant_daily_sales` | 主键 `(merchant_id,sales_date)`，净额、单量非负 |
| `merchant_daily_item_sales` | 主键 `(merchant_id,sales_date,item_type,item_id)`，排名索引 `(merchant_id,sales_date,quantity DESC,item_type DESC,item_id DESC)`，销量非负 |
| `message_dead_letter` 与 `message_outbox` | 分别新增 `consumer_group` 与可空 `target_group`，沿用原任务及归档主键 |

V6 停写回填历史支付、退款和明细，旧订单归档与重放沿用原消费组，保留原始数据。回填后的旧事件正常经过相同的业务幂等检查。[升级顺序与汇总核对 SQL](12-deployment-guide.md#从-v5-升级支付统计) · [接口返回结构](api-contract.md#积分与销售统计) · [本机验收记录](14-development-progress.md)

单笔排查可在隔离演示库执行以下只读查询，把 1 换成实际订单号。

```sql
SET @oid = 1;
SELECT o.id, o.status, o.total, p.status AS payment_status, p.amount,
       p.paid_at, p.refunded_at, s.status AS sales_status, s.sales_date
FROM orders o LEFT JOIN payment_record p ON p.order_id=o.id
LEFT JOIN sales_order_record s ON s.order_id=o.id WHERE o.id=@oid;
SELECT reason,delta,created_at FROM points_ledger WHERE order_id=@oid ORDER BY id;
SELECT id,event_type,status,attempts,target_group FROM message_outbox
WHERE business_id=@oid AND event_type<>'COUPON_CLAIM' ORDER BY created_at;
SELECT consumer_group,attempts,last_error,replayed_at,replay_outbox_id
FROM message_dead_letter WHERE business_id=@oid AND event_type<>'COUPON_CLAIM';
```
