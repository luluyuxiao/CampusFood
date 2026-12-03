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
| PATCH /admin/products/{type}/{id}/availability | {available} | Product |

Product 为 {id,type,categoryId,name,description,imageUrl,price,stock,available,items:[{dishId,name,quantity}],reviews?}。ProductInput 为 {type,categoryId,name,description,imageUrl,price,stock,available,items:[{dishId,quantity}]}，stock 在创建时使用。编辑商品的库存通过独立库存入口提交，PUT 只改菜单属性，可选 stockDelta 仅作库存变动。可售库存按商品分别管理，套餐 SKU 为独立已备份数，items 用于展示说明。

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
| GET /admin/orders | ?status=&beforeId=&limit=，当前商家 | Order[] |
| GET /admin/orders/{id} | 当前商家 | Order |
| POST /admin/orders/{id}/transition | {action,reason?}；ACCEPT、REJECT、READY、COMPLETE | Order |
| GET /admin/reviews | ?beforeId=&limit= | Review[] |
| PATCH /admin/reviews/{id} | {visible} | Review |
| GET /admin/stats | ?days=7，管理端 | {revenue,orderCount,completedCount,daily:[{date,revenue,orderCount}],popular:[{name,quantity}]} |

CartItem 为 {type,productId,name,imageUrl,price,quantity,stock,available,lineTotal}。Order 为 {id,merchantId,merchantName,status,subtotal,discount,total,expireAt,createdAt,paidAt,remark,cancelReason,lastUrgedAt,details:[{id,type,productId,name,unitPrice,quantity,lineTotal,reviewed}],couponId}。状态为 PENDING_PAYMENT、PAID、PREPARING、READY、COMPLETED、CANCELLED。Review 为 {id,orderId,orderDetailId,productName,rating,comment,displayName,visible,createdAt}。模拟支付幂等回调采用同一个归属与状态受控的支付事务入口，前端只调用 /pay。

## 优惠券与消息

| 方法及路径 | 请求或说明 | data |
|---|---|---|
| GET /coupons/activities | ?merchantId= | Activity[] |
| POST /coupons/activities/{id}/claim | USER | {requestId,activityId,status,message?} |
| GET /coupons/claims/{requestId} | USER，申请归属 | {requestId,activityId,status,message?} |
| GET /coupons/mine | ?merchantId= | [{id,activityId,title,amount,threshold,status,validUntil}] |
| GET /admin/coupons/activities | 当前商家 | Activity[] |
| POST /admin/coupons/activities | {title,totalStock,amount,threshold,startAt,endAt,validUntil} | Activity |
| PATCH /admin/coupons/activities/{id}/stock | {delta}，安全调整或显式拒绝活跃中调整 | Activity |
| POST /admin/coupons/activities/{id}/warm | 恢复检查与预热 | Activity |
| GET /admin/outbox | ?status=&limit= | [{id,businessId,eventType,status,attempts,nextAttemptAt,createdAt,lastError}] |
| POST /admin/outbox/{id}/retry | 重试当前商家已失败消息 | null |

Activity 为 {id,merchantId,title,totalStock,stock,amount,threshold,startAt,endAt,validUntil}。申请状态 PENDING、SUCCEEDED、FAILED，领取前置拒绝使用业务错误响应。用户券状态 AVAILABLE、LOCKED、USED，过期展示 EXPIRED。

## WebSocket

POST /auth/ws-ticket 获得 {ticket}，连接 `/ws/orders?ticket=...`。浏览器每 20 秒发送文本 `ping`，服务器回应 `pong`。通知 JSON 为 {eventId,type,orderId,status?}。用户和商家通过 REST 重取订单详情和订单列表，连接及重连时立即补拉。类型为 NEW_ORDER、ORDER_UPDATED、ORDER_URGED。

## Java 模块约定

- `com.campusfood.common.ApiResponse.success(value)` 和 `DomainException(HttpStatus status, String code, String message)`，另有静态方法 `badRequest(code,message)`、`conflict(code,message)`、`notFound(code,message)`、`unavailable(code,message)`。
- `com.campusfood.auth.RequestUser.require()` 返回 `Principal(long id, String username, String displayName, Role role, Long merchantId, String sessionId)`；`RequestUser.user()` 限制 USER，`RequestUser.staff()` 限制 STAFF/ADMIN，`RequestUser.admin()` 限制 ADMIN。所有 /admin 路径额外在拦截器拒绝 USER。
- V1 表 `merchant(id,name,description,address,enabled)`，`user(id,username,password_hash,display_name,enabled,created_at)`，`employee(id,merchant_id,username,password_hash,display_name,role,enabled,created_at)`，`category(id,merchant_id,name,sort)`，`dish`、`setmeal` 共有 `id,merchant_id,category_id,name,description,image_url,price,stock,available,updated_at`，`setmeal_dish(setmeal_id,dish_id,quantity)`。商品 type 字符串 DISH/SETMEAL。
- 订单消息统一由 `messaging.OutboxService.enqueue(eventType, businessId, merchantId, userId, status, availableAt)` 在业务事务内写入，eventType 用 ORDER_TIMEOUT、NEW_ORDER、ORDER_UPDATED、ORDER_URGED，businessId 为订单 long id，status 可空，availableAt 为 UTC Instant（超时传订单截止时间，通知传当前时间）。消费者调用 `order.OrderService.expire(long orderId)` 或 `websocket.OrderSocket.notify(String eventId,String type,long orderId,long merchantId,long userId,String status)`。订单超时提前到达由定时扫描兜底。
