# 优惠券秒杀

优惠券活动面向某一商家，发布时固定开始时间、结束时间、使用门槛、抵扣金额和券有效期。管理员可在开始前调整容量。用户每个活动可成功领券一次，前端以申请编号查询具体结果。发券最终以 MySQL 中的券、领取结果和剩余库存为准。

## 发券流程

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as CampusFood
    participant R as Redis
    participant B as RabbitMQ
    participant D as MySQL
    U->>A: 提交领取请求
    A->>R: Lua 核对活动、用户与库存
    R->>R: 登记 Stream、扣库存、暂占用户
    A-->>U: 202 + 请求编号
    A->>R: XREADGROUP 或 XAUTOCLAIM
    A->>B: 持久化发送，等待 Confirm / Return
    B-->>A: 确认已路由
    A->>R: XACK + XDEL
    B->>A: 投递领取事件
    A->>D: 事务中写结果和券，条件更新库存
    D-->>A: 提交
    A->>B: ACK
    U->>A: 查询请求编号
    A-->>U: PENDING / SUCCEEDED / FAILED
    A->>R: 按已提交结果结算暂占
```

| 入口 | 职责 |
| --- | --- |
| `CouponAdminController`、`CouponManagement` | 商家活动管理、容量调整和预热 |
| `CouponController`、`CouponService` | 领取受理、用户归属校验和查询 |
| `lua/coupon_claim.lua` | 类型检查、原子准入、预扣和 Stream 日志 |
| `CouponStreamRelay` | 消费者组、中继、确认及挂起事件重新认领 |
| `CouponClaimTransactions.complete` | MySQL 最终发券事务 |
| `CouponRecovery.settleDue`、`lua/coupon_finish.lua` | 存储结果后的 Redis 完成或补偿 |
| `MessageConsumers.archiveFailure`、`OutboxController` | 消费重试耗尽后的归档与商家补偿 |

## 数据与判定

| 数据 | 键与用途 |
| --- | --- |
| `coupon_activity` | 主键定位活动，保存容量、最终库存、时间、库存版本及待预热时间 |
| `user_coupon` | `(activity_id, user_id)` 联合唯一，用户与 ID 索引用于查券 |
| `coupon_claim_request` | UUID 主键负责重复消息幂等，`(redis_synced, next_sync_at, request_id)` 支持补偿扫描 |
| `cf:{coupon}:activity:{id}` | Hash，保存库存、容量、就绪状态、商家、活动时间和版本 |
| `cf:{coupon}:users:{id}` | Hash，按用户保存 `请求号\|PENDING` 或 `请求号\|SUCCEEDED` |
| `cf:{coupon}:request:{uuid}` | 领取暂存索引，供已登录所有者查询尚未落库的请求 |
| `cf:{coupon}:events` | 可恢复事件 Stream，消费者组 `rabbit-relay` |

Redis 的活动、用户暂占和请求索引保留到活动结束后七天。Stream 条目经业务投递 Confirm 后才删除，积压量取决于发布恢复速度。带 `{coupon}` 的键在同一槽内，以便脚本在同一个 Redis 节点执行。当前实现共享一个槽和一个消费组，吞吐受单节点与中继批次制约。

首次预热以 `ready=0` 写入 Redis，数据库保存初始化标记后再开放。活动提交后预热失败会保留 MySQL 待处理版本及下次预热时间。版本更新只应用容量差值，保留在途预扣。活动开始前的调整若与开放边界重叠，短时准入量可能仍是旧版本。数据库的容量条件更新依然约束最终发券。

Lua 使用 Redis 时间检查左闭右开区间 `[start_at, end_at)`。脚本写前验证 Redis 类型、库存和过期参数，避免因可预见的命令错误留下部分写入。Redis 脚本运行错误没有事务回滚能力，运维需要监控内存和预留写入空间。重复领取同一用户暂占时返回原请求号。未预热或 Redis 不可用期间，领取接口返回服务暂不可用。已经持久化的结果从数据库查询，HTTP 请求仍需通过登录会话校验。

## 并发与恢复

- 两名用户竞争最后一张券时，Lua 串行执行，第一个请求登记 Stream 并将 Redis 库存降为零。第二个请求返回已领完。MySQL 的 `stock > 0` 条件和唯一键覆盖 Redis 视图漂移及重复请求。
- 消费者以请求号插入并锁定结果行，再锁定活动行。不同请求只有进入同一活动才争用库存，检查已领、扣库与发券都在一个短事务里完成。相同请求再次投递时读取已有结果。不同请求撞上同用户唯一约束时只有一个可成功。
- 领取在活动中准入后，可以在活动结束后完成发放，只要券的有效期尚未结束，商家和用户状态也仍有效。消费者保存的是 Redis 确定的受理时间。
- Stream 写入后服务重启时，未分配条目仍可读取。已经分配的条目留在 PEL，其他实例按闲置时间通过 `XAUTOCLAIM` 重新认领。Confirm 或路由结果未知时保留条目。旧工作者可能已经投递，因此请求号保持稳定。
- DB 事务失败或提交结论不明时保留消息并重试。确定失败的结果提交后，由扫描器对当前暂占做请求号比较并归还一次库存。Redis 已补偿但记录尚未同步时，重试因暂占标记变化而不会再次增加库存。
- 消费重试耗尽时，原始事件先从死信队列归档至 MySQL，再 ACK。管理员在本商家消息补偿中重新发起投递。领取状态维持处理中，避免猜测未知事务结果后释放库存。
- Redis 使用持久化并限制关键键的驱逐。活动已经开放且关键 Redis 状态丢失时，手动预热会拒绝从数据库库存直接覆盖。应暂停准入，恢复可信的持久化数据，核对 Stream、重试队列、死信和数据库领取记录。没有可恢复 Redis 日志时，无法仅靠数据库证明所有未落库请求都已被发现。旧活动保持关闭，由运营处理未决记录。AOF 每秒刷盘仍有写入丢失窗口，数据库约束保护最终库存与每人最多一券。

## 选择与取舍

| 方案 | 本项目的取舍 |
| --- | --- |
| MySQL 同步发券 | 有清晰的单库事务边界。大量无库存请求也会占用数据库连接和库存行锁。 |
| Redis 校验后直接发 MQ | 路径短。Redis 预扣和网络发送之间的故障缺少可重放记录。 |
| Redis Lua + Stream + RabbitMQ | 将准入淘汰放在 Redis，Stream 覆盖跨组件空档，RabbitMQ 调节消费速率。需要维护三个系统的故障边界。 |
| 只使用 Redis Stream | 需要的组件更少。项目的延迟检查、死信、消费限流和重试基础设施均已有 RabbitMQ，统一消费者运维更方便。 |

## 面试问题

**RabbitMQ 发布成功时就算领券完成吗？** 发布确认表示消息已被 Broker 接纳并完成路由检查。领券完成以请求号对应的 MySQL 结果为准。

**Redis 库存减一以后服务崩溃怎么办？** 预扣和 Stream 登记在同一个 Lua 调用。其他中继继续读取新记录或重新认领 PEL，使用既有 UUID 发布。Redis 自身灾难恢复受其持久化边界约束。

**为什么数据库还要扣一次库存？** Redis 的数值控制准入。持久化库存条件更新与唯一键承担最终约束，业务恢复依赖数据库记录。

**如果数据库提交成功，但 Broker 没收到 ACK 呢？** 重投用同一个请求 UUID。事务锁住原结果行并读出成功，既不会再扣一次库存，也不会误补偿。
