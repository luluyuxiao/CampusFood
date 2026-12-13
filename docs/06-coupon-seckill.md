# 午餐券同步领取

`POST /api/coupons/activities/{id}/claim` 返回 HTTP 200 和已经提交的用户券，结构与 `GET /api/coupons/mine` 中的单张券相同。首次领取的状态为 `AVAILABLE`。同一活动、同一用户在限流窗口内允许的重试返回同一券 ID 和当前状态，已发完的活动也能查回自己的券。用户券继续支持下单锁定、支付使用和取消解锁。

## 领取流程对照

改造前，每个新用户都能进入同一个活动行的竞争。售罄以后，未领用户也会启动事务并尝试扣库存。

```mermaid
flowchart TD
    A[登录用户] --> B{用户窗口放行}
    B -->|否| R[429 用户超限]
    B -->|是| C[MySQL 开启事务并查本人券]
    C -->|已领| D[返回原券]
    C -->|未领| E{条件扣库存}
    E -->|成功| F[插券并提交]
    E -->|零行| G[再查本人券和拒绝原因]
    G -->|本人已领| D
    G -->|其他| H[返回相应业务结果]
```

改造后，活动窗口约束多人突发，售罄标记让后续请求先走只读查询。图中假定两个开关都开启。

```mermaid
flowchart TD
    U[登录用户] --> V{用户窗口放行}
    V -->|否| X[429 用户超限]
    V -->|是| W{活动窗口放行}
    W -->|否| Y[429 活动超限]
    W -->|是| K{有售罄标记}
    K -->|命中| S[只读查询本人持券和活动状态]
    S -->|已领| O[200 原券和当前状态]
    S -->|未领且售罄| N[409 优惠券已领完]
    S -->|其他拒绝原因| H[返回实际业务错误]
    S -->|仍可领| L[删除陈旧标记]
    L --> T
    K -->|未命中或标记读取失败| T[MySQL 事务内查本人券]
    T -->|已领| O
    T -->|未领| Q{条件扣一张}
    Q -->|成功| I[插券并回查券和剩余库存]
    I -->|提交成功| P[剩余为零则写标记并返回新券]
    I -->|唯一键冲突| Z[回滚后读回胜者的券]
    Z --> O
    Q -->|零行| F[再查本人券及拒绝原因]
    F -->|本人已领| O
    F -->|明确售罄| M[退出事务后补标记]
    M --> N
    F -->|其他| H
```

## 两级滑动窗口与 Redis 键

沿用[参考项目下载限流的 ZSet 思路](https://github.com/clear48/campus-resource-platform/blob/3b6b699fbfa742e370292f080cc7880bfcc1a31c/campus-resource-platform/src/main/java/com/john/campus/service/impl/DownloadRateLimiterImpl.java)。学生身份来自登录态，同一个校园网出口下的学生拥有各自的用户额度。

| 用途与示例 | 数据与默认过期 | 环境变量及默认值 |
|---|---|---|
| 用户窗口 `cf:coupon:rate:7:42` | ZSet，最近一次放行后 10 秒 | `COUPON_RATE_WINDOW_MS=10000`、`COUPON_RATE_MAX_REQUESTS=5` |
| 活动窗口 `cf:coupon:activity:rate:7` | ZSet，最近一次放行后 1 秒 | `COUPON_ACTIVITY_RATE_ENABLED=true`、`COUPON_ACTIVITY_RATE_WINDOW_MS=1000`、`COUPON_ACTIVITY_RATE_MAX_REQUESTS=200` |
| 售罄提示 `cf:coupon:soldout:7` | String，值 `1`，写入后 30 秒 | `COUPON_SOLD_OUT_ENABLED=true`、`COUPON_SOLD_OUT_TTL_SECONDS=30` |

1. `CouponRateLimiter` 先调用用户窗口，再按开关调用活动窗口。每次调用只传一个键，两个键可以位于 Redis Cluster 的不同槽。每级检查和写入各自原子，两级之间没有跨键事务。部署到同一 Redis 的应用实例共享额度，需保持各实例配置一致。
2. [Lua 脚本](../backend/src/main/resources/lua/coupon_rate_limit.lua)用 Redis `TIME` 计算毫秒时间 t，`ZREMRANGEBYSCORE` 删除分数 ≤ t−窗口长度的记录，保留左开右闭窗口。若 `ZCARD` 已达上限则立即拒绝，否则 `ZADD` 写入时间分数和本次请求的随机 UUID，`PEXPIRE` 设置一个窗口长度的 TTL。同毫秒内不同请求不会互相覆盖。
3. 用户拒绝不占活动额度。活动拒绝保留用户计数，抑制连续重试。各级拒绝都不在本级加计数或续期。已通过的请求即使最终是重试、无资格或售罄，也占用通过的窗口额度。两个 429 错误码见[接口约定](api-contract.md#优惠券与消息)。
4. 限流异常或脚本结果为空返回 503，不绕开准入。限流之后的标记访问失败只影响优化路径。共享限额控制进入领券逻辑的请求数，认证、Redis 会话检查及账号查询仍有成本。一个窗口内可以瞬时放行全部额度，不保证均匀排队、公平分配或限制同时在途的事务数。

## 售罄后怎样保留重试语义

- **最后一张**。插券后的原查询已经关联活动表，增加内部列 `remaining_stock`，复用该查询的结果，不增加成功请求 SQL 或响应字段。当前事务持有库存行锁。库存为零时向 Spring 登记 `afterCommit`，只在最外层事务成功提交后执行带 TTL 的 `SET NX`。插入失败、唯一键冲突或外层回滚均不会发布该标记。
- **确认售罄与丢失恢复**。未命中时仍执行原事务。扣减影响零行且再查本人未领取时，按商家、用户、时间、余量判断原因。只有明确的 `COUPON_SOLD_OUT` 才在无写入的事务退出后补标记。不存在、停用、未开始、已结束、数据库异常均不补。并发补标记不会延长现有 TTL。
- **只读处理**。命中后，单条 SELECT 在同一快照中先用 `EXISTS` 查本人，再用与扣减失败路径共用的条件判断资格和库存。已领取者再查最新券，保留原 ID 及 `AVAILABLE/LOCKED/USED/EXPIRED` 状态。未领取者由 MySQL 确认售罄才返回 409。两种情况均跳过发券事务、库存 UPDATE 与 INSERT。到期、商家停用等仍按实时状态响应。读库开销及鉴权仍然存在。
- **调库存和旧回写**。商家只能在开始前调整。非零调整成功后在提交回调中删除标记，回滚保留原值。下单、支付、取消只改变用户券状态，不回补活动库存。若删除失败、旧写入迟到或人工修复了库存，下一次查到仍可领取时删除提示并进入原事务。并发清理误删新提示至多导致再次回源，不会多发或少发。无需新增表、异步消费或双写补偿。
- **Redis 异常**。限流已通过时，标记读取异常回源，写入或删除异常仅记告警。提交后不把 Redis 错误返回成发券失败。回调同步执行，慢 Redis 仍可能拖长请求及占用连接时间。整体 Redis 故障会先影响会话或准入，不能承诺全站降级可领。

## MySQL 短事务

1. 以 READ COMMITTED 开始事务，按 `(activity_id,user_id)` 查回已有券。
2. 条件 UPDATE 在数据库中校验商家启用、用户可用、活动时间满足左闭右开区间且 `stock > 0`，成功时扣一张。同一事务插入 `user_coupon`，以活动有效期为准。
3. 如果两次请求同时查到本人未领且均有库存，后一个插入可触发唯一约束。异常退出整个事务，撤销该次扣减，然后在事务外读回成功的券。数据库写入的其他错误向上传播。
4. 如果别人扣完库存，UPDATE 影响零行。再次查询本人券可看到等待行锁期间提交的结果，再区分尚未开始、结束、已售罄等情形。这覆盖了同一用户争抢最后一张和客户端丢失成功响应后重试。
5. 新请求只写活动库存和用户券。后台列表、库存调整和商家管理复用 MySQL 活动数据，容量调整保留开始前时间条件和范围检查。每个活动仍有一条库存热点行。

资格和库存以 UPDATE 执行时的 MySQL UTC 时间为准，客户端点击到领取响应包含数据库提交。限流允许的重复请求优先返回已发的券。活动未开始、已结束和售罄使用 HTTP 409，分别为 `COUPON_NOT_STARTED`、`COUPON_ENDED` 和 `COUPON_SOLD_OUT`。

## 从 Redis Stream 与 RabbitMQ 版本切换

1. 在网关暂停全部实例的领券 POST 和商家修改券活动入口，保留旧版本中继、消费、历史查询与补偿任务运行。记录冻结时间、MySQL 备份、Redis/AOF 和 RabbitMQ 队列快照。
2. 检查旧 Stream 的 XLEN、消费组待分配数量及 XPENDING，确认全部清零。检查领券主队列、重试队列、死信队列的 ready/unacked 数，已归档但尚未补发的失败按商家在旧后台重放。等旧版本消费、ACK 和 Redis 结算完成。
3. 核对数据库，以下查询应返回空结果。逐一核对旧 Redis 用户暂占中的 PENDING 请求号和数据库已有终态，处理缺失或不确定的结果后再切流。保留历史归档及当时的核对记录。

```sql
SELECT request_id, activity_id, user_id, status
FROM coupon_claim_request WHERE status = 'PENDING' OR redis_synced = FALSE;

SELECT a.id, a.total_stock, a.stock, COUNT(c.id) AS issued
FROM coupon_activity a LEFT JOIN user_coupon c ON c.activity_id = a.id
GROUP BY a.id, a.total_stock, a.stock HAVING a.total_stock <> a.stock + COUNT(c.id);

SELECT id FROM message_outbox
WHERE event_type = 'COUPON_CLAIM' AND status <> 'SENT';
SELECT id FROM message_dead_letter
WHERE event_type = 'COUPON_CLAIM' AND replayed_at IS NULL;
```

4. 下线旧应用，按消息部署说明完成订单消息切换，启动新版并恢复流量。保留 V1–V3、`user_coupon`、`coupon_claim_request` 及旧预热字段。已签发、已锁和已用券均按原数据使用。`GET /api/coupons/claims/{requestId}` 保留本人旧申请的 MySQL 只读查询。
5. 回滚观察期内保留旧 Stream、持久化文件和备份。过期的旧暂占由 TTL 清理。确认无需回滚后仅清理已盘点的 `cf:{coupon}:events`、旧活动、用户及请求键。新限流键使用不同前缀。在旧版本重新接收流量前必须重新核对库存与在途事件，新版发放的券也要纳入核对。
