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
    ORDER_DETAIL ||--o| REVIEW : receives
    MERCHANT ||--o{ COUPON_ACTIVITY : publishes
    COUPON_ACTIVITY ||--o{ USER_COUPON : issues
    USER ||--o{ COUPON_CLAIM_REQUEST : requests
    MERCHANT ||--o{ MESSAGE_OUTBOX : owns
```

| 键或索引 | 支撑的写入约束与读取 |
|---|---|
| `user.username`、`employee.username` 唯一 | 用户和管理入口各自通过用户名查找唯一账号 |
| 分类与 SKU 的 `(id,merchant_id)` | 复合外键约束商品分类、套餐组成属于同一商家 |
| `category(merchant_id,sort,id)` 与 SKU 的 `(merchant_id,category_id,id)` | 商家菜单和分类读取，关键词用绑定参数匹配 |
| 购物车 `(user_id,merchant_id,item_type,item_id)` 主键 | 一定粒度的数量修改可执行 upsert，同时支持按用户和店分组 |
| `orders(user_id,request_key)` 唯一 | 提交重试对应同一个订单，业务边界在用户与请求键 |
| `orders(user_id,id)`、`orders(merchant_id,id)` | 用户和商家的订单游标翻页 |
| `orders(status,expire_at,id)` | 找到待支付的过期订单，扫描按截止时间和主键定位 |
| `orders(merchant_id,created_at)`、`orders(merchant_id,paid_at)` | 分别统计下单日期与实际收款日期 |
| `order_detail(order_id,item_type,item_id)`、`payment_record(order_id)` 唯一 | 按订单读明细，单订单只有一条本地支付流水 |
| `review(order_detail_id)` 唯一，公开读取组合索引 | 一个已完成订单明细一次评价，按商家、商品和可见性取最近评价 |
| `user_coupon(activity_id,user_id)` 唯一、`coupon_claim_request.request_id` 主键 | 一人一次领取与消息幂等使用独立维度 |
| `message_outbox(status,next_attempt_at,id)`、商家创建时间索引 | 认领到期工作，管理员按商家筛查消息 |
| `catalog_invalidation(merchant_id)` 主键，按重试时间索引 | 合并同一商家失效请求，CAS 删除当前变化标识 |

## 并发与事务

- 下单事务锁用户行，确定购物车边界。按商品类型和 ID 顺序预留库存，条件更新同时限制店铺、上架状态和可售数量。保存券锁、订单与明细快照、Outbox 后一并提交。
- 支付、拒单和取消以订单现状和截止时间为条件。取消仅在赢得状态迁移后释放库存与符合条件的券。已用的券由对应订单编号定位。
- 秒杀消费者先以申请号和活动锁缩小竞争范围，再通过条件扣减和唯一约束持久化结果。状态不确定的事务失败交给消息重试。
- 菜单事务内写变更和失效记录。Redis 删除与 RabbitMQ 发布在数据库事务结束后处理。
- SKU 的两种多态引用在业务事务内按 `item_type` 定位，订单详情保留历史名称和单价。订单券引用由订单事务校验，保持 V2 与 V3 的迁移顺序。

关键字段都通过用途明确的索引访问。数据库吞吐还受到库存热点行、活动热点行和连接池容量约束。索引可以缩短定位时间，事务时长取决于持锁后执行的语句数量。
