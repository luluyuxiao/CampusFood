# 订单、履约与库存

用户的购物车按账号和商家保存。提交订单时，服务端用 MySQL 中当前价格结算并预留可售库存。每个单品和预组装套餐都有自己的库存。套餐配方展示组成，备货时直接维护套餐份数。

## 状态和入口

```mermaid
stateDiagram-v2
    [*] --> PENDING_PAYMENT: 下单与库存预留
    PENDING_PAYMENT --> PAID: 截止前模拟支付
    PENDING_PAYMENT --> CANCELLED: 主动取消或支付超时
    PAID --> PREPARING: 商家接单
    PAID --> CANCELLED: 商家拒单与模拟退款
    PREPARING --> READY: 制作完成
    READY --> COMPLETED: 取餐完成
```

用户只能访问自己的购物车、订单和评价，员工只能操作当前商家的订单。催单允许在 `PAID` 和 `PREPARING` 状态提交，同一订单最短间隔 60 秒。已完成订单的每个明细允许提交一条评价。员工可隐藏评价，菜单详情仅公开可见评价的正文、评分、展示名及日期。商家统计以校园日历日聚合，订单量按创建日期，收入按支付日期并扣除已模拟退款的订单。

- HTTP 入口为 `CartController`、`OrderController` 和 `MerchantActivityController`。
- `OrderModels.Action` 限定商家动作，`OrderService` 划分写事务，`OrderMapper` 和 `InventoryMapper` 持有条件更新。
- `OrderExpiryScanner` 以截止时间和订单 ID 分页扫描。RabbitMQ 消费者与扫描器调用同一个 `OrderService.expire`。
- 本地模拟支付经 `POST /api/orders/{id}/pay` 或 `POST /api/orders/{id}/pay/callback` 发起。两者验证当前登录用户的订单归属，并复用同一事务。

## 提交订单

1. 按用户主键加行锁。购物车写入也采用同一行锁，所以添加商品与结算清空不会覆盖彼此。检查 `(user_id, request_key)` 是否命中已提交订单。同一键和同一商家、券、备注重放时返回原订单，参数变化返回冲突。
2. 读取该商家购物车的商品类型和数量，按 `(item_type, item_id)` 锁定 SKU。用锁内的商品名称、单价和上下架状态结算。带 `stock >= quantity` 的 SQL 负责每一行的库存扣减。
3. 校验用户券所属用户、活动商家、最低金额和有效期。折扣至多为小计。写订单后让用户券从 `AVAILABLE` 转为 `LOCKED` 并记录 `locked_order_id`。已锁定的折扣在支付窗口内有效，退券后能否继续使用取决于券自己的截止时间。
4. 写入 `order_detail` 快照、清空该商家购物车、在 Outbox 中登记超时检查。真实截止时间由 MySQL 写入 `orders.expire_at`，默认 900 秒。库存、券、订单、购物车和 Outbox 在一笔事务中提交。

数量条件更新将库存约束保留在 MySQL。读取商品行锁的目的是冻结结算的价格和上下架快照，同时给边界状态提供清晰的串行顺序。其他买家只在争用相同 SKU 时互相等待。前台 Redis 缓存承担目录读取加速，结算、锁券、支付和订单状态全部使用 MySQL 权威数据。

## 支付与取消竞争

```mermaid
sequenceDiagram
    participant P as 模拟支付
    participant T as 超时消费者或扫描器
    participant D as MySQL
    par 支付尝试
        P->>D: 按订单 ID 和归属锁行
    and 超时尝试
        T->>D: 尝试锁定同一订单
    end
    alt 支付先加锁且仍未到期
        P->>D: PENDING_PAYMENT 且 expire_at 大于当前 DB 时间
        P->>D: 更新 PAID、支付流水、核销券、写 Outbox
        P->>D: 提交并释放锁
        D-->>T: 看到 PAID，幂等退出
    else 超时先加锁且已到期
        T->>D: PENDING_PAYMENT 且 expire_at 小于等于当前 DB 时间
        T->>D: 更新 CANCELLED、退库存和券、写 Outbox
        T->>D: 提交并释放锁
        D-->>P: 看到 CANCELLED，拒绝支付
    end
```

支付成功以持锁后条件更新生效的数据库时间为准。支付 SQL 用 `expire_at > UTC_TIMESTAMP(6)`，超时 SQL 用 `expire_at <= UTC_TIMESTAMP(6)`。即使支付请求进入服务时还有效，等待锁跨过了截止时间也会失败。主动取消依赖待支付状态。商家拒单依赖待接单状态，恢复库存、释放已核销券，并将模拟支付流水标记为 `REFUNDED`。

同一订单只能生成一条支付流水。重复支付检查 `paid_at` 并返回当前状态，重复取消仅查现状。释放券时校验当前券状态和 `locked_order_id`。库存恢复采用与下单相同的 SKU 顺序，即使商品已下架，也会释放该订单原有的预留。

## 恢复、表与索引

| 记录 | 用途 |
| --- | --- |
| `shopping_cart` | `(user_id, merchant_id, item_type, item_id)` 唯一定位一条选购记录，并支持同一商家的结算查询。 |
| `orders` | 用户请求唯一键保证提交幂等。用户和商家各有以订单 ID 结尾的列表索引。时间扫描用 `(status, expire_at, id)`，统计用商家和创建时间或支付时间。 |
| `order_detail` | 单价、数量、商品类型及展示名固定为下单快照。同一订单的 SKU 键唯一并支持详情批量读取。 |
| `payment_record` | 订单号与模拟交易流水号分别唯一。拒单保留原流水并记退款时间。 |
| `user_coupon`、`message_outbox` | 按券和订单校验占用归属。超时和通知事件与状态写入同一个 MySQL 事务。 |
| `review` | `order_detail_id` 唯一。租户和产品索引分别供商家管理及公开详情查询。 |

事务中途抛错会整体回滚。提交后 ACK 丢失时，超时重投看见终态即返回。提前到达的超时消息不执行取消。订单过期未收到消息时，扫描器沿排序游标继续查找。多副本可能扫描到同一候选，订单行锁与状态条件更新只允许一个事务释放资源。单条候选失败会记录日志与 Actuator 指标 `campusfood.order.expiry.scan`，余下候选继续处理。

把可售库存放进 Redis 可减少数据库访问，同时需要处理 Redis 预扣与 MySQL 订单提交之间的故障窗口。当前方案保留单库原子性，在热门 SKU 上会发生行锁等待。乐观版本号也能关联价格和库存，但在高争用下需要更多重读与重试。发送消息和 WebSocket 推送均在业务事务之后执行。模拟支付只写本地流水；引入真实渠道时还需要签名验真、外部流水幂等、主动对账及退款状态。

## 复现及面试问题

启动 Docker 后运行 `mvn -f backend/pom.xml verify -Dit.test=OrderMySqlIT`。Testcontainers 会创建隔离的 MySQL 8.0.44，常规 `verify` 也会运行同一测试。Docker 不可用时集成测试标记为跳过。用例覆盖限量 SKU 并发、重复请求、支付先成功、超时先取消、状态更新后故障回滚及扫描补偿。测试在 Outbox 调用点注入异常，使用真实 MySQL 验证整笔事务。

- **为什么已有行锁还要用条件更新？** 行锁让状态、时间和库存读取有明确顺序，条件更新把业务边界落实到数据库语句的执行时刻。只有成功更新的事务能够释放资源。
- **用户双击两次下单还会扣两次库存吗？** 同一用户的两次事务先在用户行上排序。第二次拿锁后能查到已提交的业务键，同参数直接返回已有订单。
- **券有活动库存和用户券库存之分吗？** 领取环节扣活动库存。订单仅把属于该用户的券从可用切到锁定、已用，或者把占用释放回原来的用户券。取消不会增加活动可领库存。
- **如何证明断网或消息重送不会造成多退？** 数据库事务失败会撤消状态与资源变更，重试可重新争夺待支付状态。提交后的重投判定当前不是待支付，库存恢复分支不会执行。
