# 午餐券同步领取

`POST /api/coupons/activities/{id}/claim` 返回 HTTP 200 和已经提交的用户券，结构与 `GET /api/coupons/mine` 中的单张券相同。首次领取的状态为 `AVAILABLE`。同一活动、同一用户在限流窗口内允许的重试返回同一券 ID 和当前状态，已发完的活动也能查回自己的券。用户券继续支持下单锁定、支付使用和取消解锁。

## 入口滑动窗口

限流采用参考项目下载接口的 ZSet 滑动窗口和 Lua 原子清理、计数、写入思路。校园点餐按“活动＋学生账号”计数，同一校园网出口下的学生分别使用各自的配额。[参考项目下载限流实现](https://github.com/clear48/campus-resource-platform/blob/3b6b699fbfa742e370292f080cc7880bfcc1a31c/campus-resource-platform/src/main/java/com/john/campus/service/impl/DownloadRateLimiterImpl.java)

用户身份取自认证会话。Lua 在 `cf:coupon:rate:<activityId>:<userId>` 的 ZSet 上使用 Redis TIME，删除窗口左边界及更早的元素，再检查数量、添加 UUID、重设过期时间。并发请求即使在同一毫秒到达也分别计数。超过上限返回 429 `COUPON_RATE_LIMITED`。不同学生或活动各自计数。Redis 故障返回 503，避免让无限制流量进入领券事务。

默认窗口为 10,000 毫秒，允许 5 次，通过 `COUPON_RATE_WINDOW_MS`、`COUPON_RATE_MAX_REQUESTS` 配置。窗口记录成功通过限流的请求次数，包含随后由 MySQL 判定售罄的请求。

## MySQL 短事务

1. 以 READ COMMITTED 开始事务，按 `(activity_id,user_id)` 查回已有券。
2. 条件 UPDATE 在数据库中校验商家营业、用户可用、活动时间满足左闭右开区间且 `stock > 0`，成功时扣一张。同一事务插入 `user_coupon`，以活动有效期为准。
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
