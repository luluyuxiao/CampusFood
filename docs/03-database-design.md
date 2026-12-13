# 数据库设计

Flyway 脚本位于 `backend/src/main/resources/db/migration/`，从身份和菜单开始，接着创建订单域、优惠券和可靠消息。应用和数据库会话使用 UTC，时间窗口以 `DATETIME(6)` 保存，HTTP 返回 ISO 8601。金额采用 `DECIMAL` 和 `BigDecimal`。

```mermaid
erDiagram
    MERCHANT ||--o{ EMPLOYEE : employs
    MERCHANT ||--o{ CATEGORY : groups
    CATEGORY ||--o{ DISH : contains
    CATEGORY ||--o{ SETMEAL : contains
    SETMEAL ||--o{ SETMEAL_DISH : includes
    DISH ||--o{ SETMEAL_DISH : component
    USER ||--o{ SHOPPING_CART : has
    USER ||--o{ ORDERS : places
    ORDERS ||--|{ ORDER_DETAIL : records
    ORDERS ||--o| PAYMENT_RECORD : settles
    ORDERS ||--o{ POINTS_LEDGER : earns
    USER ||--o{ POINTS_LEDGER : owns
    ORDERS ||--o| SALES_ORDER_RECORD : accounts
    MERCHANT ||--o{ MERCHANT_DAILY_SALES : totals
    MERCHANT ||--o{ MERCHANT_DAILY_ITEM_SALES : ranks
    ORDER_DETAIL ||--o| REVIEW : receives
    MERCHANT ||--o{ COUPON_ACTIVITY : publishes
    COUPON_ACTIVITY ||--o{ USER_COUPON : issues
    EMPLOYEE ||--o{ ORDERS : redeems
    MERCHANT ||--o{ MESSAGE_OUTBOX : owns
    MERCHANT ||--o{ INVENTORY_MOVEMENT : tracks
    ORDERS o|--o{ INVENTORY_MOVEMENT : changes
```

| 键或索引 | 支撑的写入约束与读取 |
|---|---|
| `user.username`、`employee.username` 唯一 | 用户和管理入口各自通过用户名查找唯一账号 |
| 分类与 SKU 的 `(id,merchant_id)` | 复合外键约束商品分类、套餐组成属于同一商家 |
| `category(merchant_id,sort,id)` 与 SKU 的 `(merchant_id,category_id,id)` | 商家菜单和分类读取，关键词用绑定参数匹配 |
| 购物车 `(user_id,merchant_id,item_type,item_id)` 主键 | 一定粒度的数量修改可执行 upsert，同时支持按用户和店分组 |
| `orders(user_id,request_key)` 唯一 | 提交重试对应同一个订单，业务边界在用户与请求键 |
| `inventory_movement(order_id,item_type,item_id,order_effect)` 唯一 | 一个订单的同一 SKU 各允许一笔预留和一笔回补。用户取消、支付超时、商家拒单共享 RELEASE |
| `inventory_movement(merchant_id,item_type,item_id,created_at,id)` | 本店某个菜品或套餐按时间和 ID 倒序翻页 |
| `orders(user_id,id)`、`orders(merchant_id,id)` | 用户和商家的订单游标翻页 |
| `orders(status,expire_at,id)` | 找到待支付的过期订单，扫描按截止时间和主键定位 |
| `orders(merchant_id,created_at)`、`orders(merchant_id,paid_at)` | 分别统计下单日期与实际收款日期 |
| `order_detail(order_id,item_type,item_id)`、`payment_record(order_id)` 唯一 | 按订单读明细，单订单只有一条本地支付流水 |
| `points_ledger(order_id,reason)` 唯一，`(user_id,created_at DESC,id DESC)` | 每单至多一笔 PAYMENT 和一笔 REFUND，按用户聚合余额并查最近 20 条 |
| `sales_order_record(order_id)` 主键，`(merchant_id,sales_date,status)` | 一笔订单只统计一次，保留原始实付、营业日和 COUNTED / REFUNDED 状态 |
| `merchant_daily_sales(merchant_id,sales_date)` 主键 | 商家单日净额 DECIMAL(22,2) 和有效支付单量，同一事务更新 |
| `merchant_daily_item_sales(merchant_id,sales_date,item_type,item_id)` 主键 | SKU 销量，另有商家、日期、销量降序、类型和 ID 降序的覆盖索引 |
| `message_dead_letter.consumer_group`、`message_outbox.target_group` | 归档主键由投递任务与组派生，定向重放保留目标组。原始投递的目标组为空 |
| `review(order_detail_id)` 唯一，公开读取组合索引 | 一个已完成订单明细一次评价，按商家、商品和可见性取最近评价 |
| `user_coupon(activity_id,user_id)` 唯一 | 同一活动每人仅一张，支持重试按唯一键查回用户券 |
| `coupon_claim_request.request_id` 主键 | 旧异步申请按 ID 和归属只读查询，新领取直接返回用户券 |
| `orders.pickup_digest` 唯一 | 凭证仅保存 32 字节 SHA-256 摘要，有效期、核销员工外键及时间随订单保存 |
| V7 `idx_orders_merchant_pending(merchant_id,status,paid_at,id)` | 本店 PAID 的计数、最早支付时间和超时订单顺序。总数与取前 20 个 ID 分开计算 |
| V8 `message_outbox.relay_active` 和 `idx_outbox_relay_due(relay_active,next_attempt_at,id)` | 虚拟列把可参与投递的两种状态放进同一有序范围，批量锁定时按到期时间和 ID 取数 |
| 原 `message_outbox(status,next_attempt_at,id)`、商家创建时间索引 | 保留按状态检索及商家筛查能力 |
| `catalog_invalidation(merchant_id)` 主键，按重试时间索引 | 合并同一商家失效请求，CAS 删除当前变化标识 |

## 并发与事务

- V8 的 `relay_active` 由 MySQL 自动计算。排除 COUPON_CLAIM 后，PENDING 和 SENDING 为 1，其他记录为 0。到期条件继续使用 `next_attempt_at <= UTC_TIMESTAMP(6)`。旧索引把两种状态分为两段，合并排序可能扩大加锁范围。新索引让两者按时间连续扫描，命中后再按主键批量设置令牌、到期时间和次数。V7、V8 不修改旧事件信封、状态、支付时间或订单规则。

- 下单事务锁用户行，确定购物车边界。按商品类型和 ID 顺序预留库存，条件更新同时限制店铺、上架状态和可售数量。保存券锁、订单与明细快照、Outbox 后一并提交。
- 商品写事务持有 SKU 行锁，通过 `INSERT ... SELECT` 从同一行拷贝刚写入的库存到 `stock_after`。流水同时保存带符号的 `delta`。数据库从具体原因生成 `order_effect`，同一订单即使换一种回补原因，也受同一唯一键约束。人工调整没有订单号，每次提交有独立的流水主键和员工 ID。
- 支付、拒单和取消以订单现状和截止时间为条件。取消仅在赢得状态迁移后释放库存与符合条件的券。已用的券由对应订单编号定位。
- 领券在同一 READ COMMITTED 事务中检查资格、按 `stock > 0` 扣减并插券。唯一键冲突触发整笔回滚，随后读取本人已提交的券。
- 签发短效取餐码和核销均锁订单。核销事务确定本店员工、摘要、截止时间、READY 状态，记录员工与时间并写入通知 Outbox。使用原凭证再扫可查回核销结果。
- 菜单事务内写变更和失效记录。缓存版本切换在提交后处理，订单 Outbox 由中继发送到 RocketMQ。
- SKU 的两种多态引用在业务事务内按 `item_type` 定位，订单详情保留历史名称和单价。订单券引用由订单事务校验，保持 V2 与 V3 的迁移顺序。

关键字段都通过用途明确的索引访问。数据库吞吐还受到库存热点行、活动热点行和连接池容量约束。索引可以缩短定位时间，事务时长取决于持锁后执行的语句数量。
