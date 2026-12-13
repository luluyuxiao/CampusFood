# 前后端接口约定

所有 HTTP 路由以 `/api` 开头。成功响应为 `{"code":"OK","message":"成功","data":...}`，失败使用相应 HTTP 状态、稳定的字符串 code 和中文 message。写入无返回时 data 为 null。除显式分页外，列表返回数组。金额用十进制元，时间为 ISO 8601 UTC。鉴权头为 `Authorization: Bearer <accessToken>`。

## 身份

| 方法及路径 | 请求或说明 | data |
|---|---|---|
| POST /auth/register | {username,password,displayName} | 登录响应 |
| POST /auth/login | {username,password,portal}，portal 为 USER 或 ADMIN，后者可登录 STAFF/ADMIN | {accessToken,expiresAt,user} |
| POST /auth/logout | 已登录身份 | null |
| GET /auth/me | 已登录身份 | {id,username,displayName,role,merchantId} |
| PATCH /auth/me | {displayName} | 同 /auth/me |
| GET /admin/employees | ADMIN，当前商家 | [{id,username,displayName,role,enabled}] |
| POST /admin/employees | {username,password,displayName,role}，角色 STAFF 或 ADMIN | 员工 |
| PUT /admin/employees/{id} | {displayName,role,enabled,password?} | 员工 |

## 菜单

| 方法及路径 | 请求或说明 | data |
|---|---|---|
| GET /catalog/merchants | 公开 | [{id,name,description,address}] |
| GET /catalog/{merchantId}/categories | 公开 | [{id,name,sort}] |
| GET /catalog/{merchantId}/products | ?categoryId=&keyword=&type=DISH 或 SETMEAL，参数均可省略 | Product[] |
| GET /catalog/{merchantId}/products/{type}/{id} | 公开 | Product，含 items，菜品另带 reviews 摘要列表 |
| GET /admin/categories | 管理端 | Category[] |
| POST /admin/categories | {name,sort} | Category |
| PUT /admin/categories/{id} | {name,sort} | Category |
| DELETE /admin/categories/{id} | 只能删除未引用分类 | null |
| GET /admin/products | ?categoryId=&keyword=&type=，含下架记录 | Product[] |
| POST /admin/products | ProductInput | Product |
| PUT /admin/products/{type}/{id} | ProductInput，库存使用 stockDelta，页面用差值提交 | Product |
| PATCH /admin/products/{type}/{id}/stock | {delta} | Product |
| GET /admin/products/{type}/{id}/stock-movements | 本店 STAFF、ADMIN。可选 `beforeId`、`limit`，默认 30 条，最多 100 条 | StockMovement[] |
| PATCH /admin/products/{type}/{id}/availability | {available} | Product |

Product 为 {id,type,categoryId,name,description,imageUrl,price,stock,available,items:[{dishId,name,quantity}],reviews?}。ProductInput 为 {type,categoryId,name,description,imageUrl,price,stock,available,items:[{dishId,quantity}]}，stock 在创建时使用。编辑商品的库存通过独立库存入口提交，PUT 只改菜单属性，可选 stockDelta 仅作库存变动。可售库存按商品分别管理，套餐 SKU 为独立已备份数，items 用于展示说明。

`StockMovement` 包含 `id, merchantId, type, productId, delta, stockAfter, reason, orderId, actorType, actorId, actorName, createdAt`。按时间、流水 ID 倒序返回。翻页传本页最后一条的 `id`。路径中的商品类型为 `DISH` 或 `SETMEAL`，店铺取自员工登录态，跨店或商品不存在返回 404。调整库存沿用 ADMIN 权限，提交正数补货、负数扣减。独立的两次手工提交各生成一条有自己 ID 的流水。

| reason | 含义 | 操作来源 |
|---|---|---|
| OPENING_BALANCE | V5 上线时的商品余额 | SYSTEM |
| PRODUCT_CREATED | 新建商品的初始库存 | EMPLOYEE 或演示初始化的 SYSTEM |
| ORDER_RESERVED | 下单预留 | USER |
| USER_CANCELLED | 用户取消，回补库存 | USER |
| ORDER_EXPIRED | 待支付订单过期，回补库存 | SYSTEM |
| MERCHANT_REJECTED | 商家拒单，回补库存 | EMPLOYEE |
| MANUAL_ADJUSTMENT | 员工手工盘点或补货 | EMPLOYEE |

订单相关记录均带 `orderId`。人工操作可用 `actorId` 定位具体员工，`actorName` 展示当前员工姓名。系统操作的 `actorId` 为空。

## 购物车及订单

| 方法及路径 | 请求或说明 | data |
|---|---|---|
| GET /cart | ?merchantId= | {merchantId,items:[CartItem],total} |
| PUT /cart/items | {merchantId,type,productId,quantity}，quantity=0 删除 | 同 GET |
| DELETE /cart | ?merchantId= | null |
| POST /orders | {merchantId,couponId?,remark?}，HTTP Idempotency-Key 必填 | Order |
| GET /orders | ?status=&beforeId=&limit= | Order[] |
| GET /orders/{id} | USER，订单归属 | Order |
| POST /orders/{id}/pay | HTTP Idempotency-Key 可选，订单唯一流水 | Order |
| POST /orders/{id}/cancel | 用户手动取消待支付 | Order |
| POST /orders/{id}/urge | 商家已收款且尚未取餐 | Order |
| POST /orders/{id}/reviews | {orderDetailId,rating,comment} | Review |
| POST /orders/{id}/pickup-code | USER，本人 READY 订单；每次签发替换旧码 | {orderId,code,expiresAt} |
| POST /admin/orders/pickup/redeem | 本店 STAFF 或 ADMIN，{code} | {orderId,alreadyPickedUp,redeemedAt} |
| GET /admin/orders | ?status=&beforeId=&limit=，当前商家 | Order[] |
| GET /admin/orders/pending-summary | 本店 STAFF、ADMIN，无需请求参数 | PendingSummary |
| GET /admin/orders/{id} | 当前商家 | Order |
| POST /admin/orders/{id}/transition | {action,reason?,pickupCode?}，ACCEPT、REJECT、READY。COMPLETE 必须提交本订单的 pickupCode，并调用同一核销事务 | Order |
| GET /admin/reviews | ?beforeId=&limit= | Review[] |
| PATCH /admin/reviews/{id} | {visible} | Review |
| GET /admin/stats | ?days=7，管理端 | {revenue,orderCount,completedCount,daily:[{date,revenue,orderCount}],popular:[{name,quantity}]} |

首次结算与提交结果未知时的重试，使用同一个 `Idempotency-Key` 和原始请求体。即使购物车已清空，重试仍返回原订单。相同用户和键若改变商家、优惠券或规范化后的备注，返回 HTTP 409 `IDEMPOTENCY_KEY_REUSED`。确认结果后再发起新的购买，页面会生成新键。

CartItem 为 {type,productId,name,imageUrl,price,quantity,stock,available,lineTotal}。Order 为 {id,merchantId,merchantName,status,subtotal,discount,total,expireAt,createdAt,paidAt,remark,cancelReason,lastUrgedAt,details:[{id,type,productId,name,unitPrice,quantity,lineTotal,reviewed}],couponId}。状态为 PENDING_PAYMENT、PAID、PREPARING、READY、COMPLETED、CANCELLED。Review 为 {id,orderId,orderDetailId,productName,rating,comment,displayName,visible,createdAt}。模拟支付幂等回调采用同一个归属与状态受控的支付事务入口，前端只调用 /pay。

## 商家待接单摘要

`GET /api/admin/orders/pending-summary` 使用当前登录员工的商家 ID，附带其他 `merchantId` 不改变查询范围。未登录返回 401，普通学生返回 403。响应禁止缓存。以下为成功响应中的 `data` 示例。

```json
{
  "pendingCount": 5,
  "overdueCount": 2,
  "oldestWaitingSeconds": 120,
  "overdueOrderIds": [1001, 1003],
  "overdueAfterSeconds": 60,
  "reminderIntervalSeconds": 60,
  "pollIntervalSeconds": 10
}
```

`pendingCount` 只含本店 PAID。用 MySQL 当前时间减去支付时间计算最长等待秒数，达到阈值即计入 `overdueCount`。总数不限，`overdueOrderIds` 按 `paid_at,id` 升序最多返回 20 个。没有待接单时三个数值为 0，ID 列表为空。最后三个字段分别是超时阈值、重复提醒冷却和前台补查周期，均为正整数秒。

工作台点击提醒进入 `/admin/orders?status=PAID`。列表继续调用原有 `GET /api/admin/orders?status=PAID`，可分页查询全部待接单。[补查与去重](09-websocket.md)

## 积分与销售统计

| 方法及路径 | 可见范围 | data |
|---|---|---|
| GET /me/points | USER，按登录用户查询，无用户 ID 参数 | `{balance,entries:[{id,orderId,delta,reason,createdAt}]}` |
| GET /catalog/{merchantId}/ranking/today | 公开，仅营业商家的在架商品，停业或不存在返回 404 | `[{product:Product,quantity}]` |
| GET /admin/stats/today | STAFF、ADMIN，店铺取自当前员工身份 | `{date,revenue,paidOrders,popular:[{product:Product,quantity}]}` |

- `balance` 为全部流水的积分和，`entries` 按业务时间和 ID 倒序取最近 20 条。PAYMENT 是实付整元的正数，REFUND 是对应负数，分别使用实际支付和退款时间。不满一元不写零分流水。没有记录时返回 `{"balance":0,"entries":[]}`。
- `date` 为上海营业日（yyyy-MM-dd），`revenue` 是该日实付净额，`paidOrders` 是该日有效支付订单数。跨日退款冲回原支付日。原 `GET /admin/stats?days=7` 等区间查询仍实时聚合订单，`orderCount` 和 `completedCount` 按创建日统计订单数及其中已完成数。
- 排名从 1 开始，按数组顺序取前 10，`quantity` 表示当日净销量。同销量按 `DISH:数字ID`、`SETMEAL:数字ID` 组成的字符串逆字典序排列。后台保留仍存在的已下架商品，学生端过滤并补位。无销量返回空数组。
- 支付接口沿用原响应。积分与销售数据随 RocketMQ 各组提交分别可见，短时可能和订单状态不同步。业务规则见[支付事件设计](17-payment-events.md)。

## 优惠券与消息

| 方法及路径 | 请求或说明 | data |
|---|---|---|
| GET /coupons/activities | ?merchantId= | Activity[] |
| POST /coupons/activities/{id}/claim | USER，HTTP 200 返回本人已提交的券 | {id,activityId,title,amount,threshold,status,validUntil} |
| GET /coupons/claims/{requestId} | USER，仅本人历史异步申请 | {requestId,activityId,status,message?} |
| GET /coupons/mine | ?merchantId= | [{id,activityId,title,amount,threshold,status,validUntil}] |
| GET /admin/coupons/activities | 当前商家 | Activity[] |
| POST /admin/coupons/activities | {title,totalStock,amount,threshold,startAt,endAt,validUntil} | Activity |
| PATCH /admin/coupons/activities/{id}/stock | {delta}，安全调整或显式拒绝活跃中调整 | Activity |
| GET /admin/outbox | ADMIN，本店，?status=&limit=，默认 50，最多 100 | [{id,businessId,eventType,status,attempts,nextAttemptAt,createdAt,lastError,consumerGroup}] |
| POST /admin/outbox/{id}/retry | ADMIN，仅本店可重试记录的 UUID，无请求体 | null |

`status=DEAD` 同时列出发送失败任务和未重放的消费归档。普通发送任务的 `consumerGroup` 为空，消费归档和定向重放任务返回对应组名。归档中的 `attempts` 是消费尝试次数，发送任务中为发送次数。`businessId` 对订单事件为订单号。重试普通任务沿用原任务，重放消费归档由服务端复制原目标组，客户端不能指定组。成功表示已排队，跨店、重复重放已处理归档或记录不可重试返回 404 `OUTBOX_NOT_RETRYABLE`。

Activity 为 {id,merchantId,title,totalStock,stock,amount,threshold,startAt,endAt,validUntil}。旧申请保留 PENDING、SUCCEEDED、FAILED 历史状态。新申请同步返回用户券。用户券状态 AVAILABLE、LOCKED、USED，过期展示 EXPIRED。

领取先校验用户窗口，再校验活动共享窗口。已领用户通过限流后重试，即使售罄或活动结束，仍返回 200、相同券 ID 和当前状态。响应丢失时也可直接查询 `GET /coupons/mine`。客户端收到 429 后应等待再试，避免连续点击。

| HTTP | code | 提示或含义 |
|---|---|---|
| 429 | `COUPON_RATE_LIMITED` | 领取过于频繁，请稍后重试。 |
| 429 | `COUPON_ACTIVITY_RATE_LIMITED` | 当前活动参与人数较多，请稍后重试。 |
| 409 | `COUPON_SOLD_OUT` | 本人未领，数据库确认优惠券已领完 |
| 409 | `COUPON_NOT_STARTED`、`COUPON_ENDED`、`COUPON_ACTIVITY_CHANGED` | 尚未开始、已结束或活动状态有变 |
| 503 | `COUPON_TEMPORARILY_UNAVAILABLE` | 限流脚本执行异常，领券服务暂不可用 |

售罄标记只影响查询路径。标记读写异常不单独返回 503。活动库存仅允许商家在开始前调整，调整成功提交后清理标记。[键与计数规则](06-coupon-seckill.md)

取餐凭据默认有效 120 秒。错误码、已换领的码或外店码返回 404 PICKUP_CODE_INVALID，过期返回 409 PICKUP_CODE_EXPIRED。已核销的同一码在本店重扫返回原核销时间和 alreadyPickedUp=true，缺少凭据的 COMPLETE 返回 400 PICKUP_CODE_REQUIRED。

## WebSocket

POST /auth/ws-ticket 获得 {ticket}，连接 `/ws/orders?ticket=...`。浏览器每 20 秒发送文本 `ping`，服务器回应 `pong`。通知 JSON 为 {eventId,type,orderId,status?}。用户和商家通过 REST 重取订单详情和订单列表，连接及重连时立即补拉。类型为 NEW_ORDER、ORDER_UPDATED、ORDER_URGED。

`NEW_ORDER + PAID` 发往订单所属用户的在线设备和本店商家。催单只提醒本店，状态变化通知双方。客户端按 `eventId` 去重，支付接口与推送共用本标签页的订单号提示记录。延迟通知以最新订单为准。

## Java 模块约定

- `com.campusfood.common.ApiResponse.success(value)` 和 `DomainException(HttpStatus status, String code, String message)`，另有静态方法 `badRequest(code,message)`、`conflict(code,message)`、`notFound(code,message)`、`unavailable(code,message)`。
- `com.campusfood.auth.RequestUser.require()` 返回 `Principal(long id, String username, String displayName, Role role, Long merchantId, String sessionId)`，类型位于 `com.campusfood.auth.model`。`RequestUser.user()` 限制 USER，`RequestUser.staff()` 限制 STAFF/ADMIN，`RequestUser.admin()` 限制 ADMIN。所有 /admin 路径额外在拦截器拒绝 USER。
- V1 表 `merchant(id,name,description,address,enabled)`，`user(id,username,password_hash,display_name,enabled,created_at)`，`employee(id,merchant_id,username,password_hash,display_name,role,enabled,created_at)`，`category(id,merchant_id,name,sort)`，`dish`、`setmeal` 共有 `id,merchant_id,category_id,name,description,image_url,price,stock,available,updated_at`，`setmeal_dish(setmeal_id,dish_id,quantity)`。商品 type 字符串 DISH/SETMEAL。
- 订单事务调用 `OutboxService.orderTimeout` 记录待支付的 UTC 截止时间，调用 `orderNotification` 记录新单、状态变更和催单。订单组调用 `OrderService.expire` 或 `OrderSocket.notify`。订单超时提前到达由定时扫描兜底。积分组和销售组分别调用 `PointsService.reconcile` 和 `SalesService.reconcile`，两者均传入订单 ID、商家 ID、用户 ID。
