# 系统架构

CampusFood 在一个 Spring Boot 进程中组织身份、菜单、订单、优惠券、积分、销售统计、消息和实时通信模块。浏览器通过 Vite 或 Nginx 同源代理访问 HTTP 与 WebSocket。订单与库存可以在一个 MySQL 事务内提交，部署只有一个后端制品。

```mermaid
flowchart LR
    U[用户端] --> Proxy[Vite 或 Nginx]
    A[管理端] --> Proxy
    Proxy --> MVC[Spring MVC 和 JWT 拦截器]
    Proxy --> WS[WebSocket]
    MVC --> Catalog[菜单]
    MVC --> Order[购物车和订单]
    MVC --> Coupon[优惠券]
    Catalog --> Mysql[(MySQL)]
    Catalog --> Redis[(Redis)]
    Order --> Mysql
    Coupon --> Redis
    Coupon --> Mysql
    Mysql --> Outbox[按发送容量批量认领 Outbox]
    Outbox --> Pool[独立有界发送线程池]
    Pool --> MQ[(RocketMQ 5)]
    Pool -->|校验租约写回| Mysql
    A -->|事件触发及前台定时补查| Summary[本店待接单摘要]
    Summary -->|PAID| Mysql
    MQ --> Consumer[订单通知与超时组]
    MQ --> Points[积分组]
    MQ --> Sales[销售统计组]
    Points --> Mysql
    Sales --> Mysql
    Sales -.提交后失效.-> Redis
    MVC --> Read[积分和今日经营查询]
    Read --> Mysql
    Read --> Redis
    Consumer --> Mysql
    Consumer --> Redis
    Redis -.实时事件.-> WS
```

| 模块 | 入口 | 持久事实或主要机制 |
|---|---|---|
| auth | `AuthController`、`AuthWebConfig`、`EmployeeController` | MySQL 账号、BCrypt、JWT、Redis 会话 |
| catalog | `CatalogController`、`CatalogAdminController` | MySQL 菜单、Redis 元数据、Redisson 回填锁 |
| order | `OrderController`、`OrderService`、`OrderExpiryScanner` | MySQL 状态、订单快照、库存条件更新、一次性取餐核销 |
| coupon | `CouponController`、`CouponAdminController`、`CouponRateLimiter`、`CouponSoldOutMarker` | 用户及活动两级滑动窗口、售罄只读校验、MySQL 同步扣库存及发券 |
| messaging | `OutboxService`、`OutboxRelay`、`MessageConsumers` | 事务 Outbox、批量认领、受限并发投递、定时消息、消费重试与定向重放 |
| points | `PointsController`、`PointsService` | 按订单记录实际支付积分和全额退款扣回，流水求和得余额 |
| sales | `SalesService`、`RankingController`、`RankingService` | 按原支付日累计净额、有效单数和分 SKU 销量，学生热销榜使用短期 ZSet |
| websocket | `SocketConfig`、`OrderSocket` | Redis Pub/Sub 和单实例本地连接表 |

各模块按业务分包。包内的 `controller` 接收 HTTP 请求，`service` 处理业务操作和事务，`mapper` 使用参数化 SQL 访问 MySQL，`model` 放置请求、响应和数据对象。以下以订单模块为例。

```text
com.campusfood.order
├── controller/OrderController.java
├── service/OrderService.java
├── mapper/OrderMapper.java
└── model/OrderModels.java
```

数据库约束承担库存和领取的最后一道校验。HTTP 保存业务结果，后台调度器和消费者处理延迟工作，浏览器遇到推送缺口时重新查询订单。

访问模式与技术取舍：

- MySQL 内事务适用于订单、库存、优惠券和 Outbox 同库变更。服务拆分会把该路径变成跨组件补偿协议，也增加演示部署的运维面。
- Redis 用于菜单读取、会话、领券限流、短期售罄提示和跨实例通知。菜单读取和售罄标记读取异常时回源 MySQL，领券限流服务故障时返回 503。
- RocketMQ 将待支付订单的截止检查投递到定时主题，将状态事件投递到普通主题。数据库逾期扫描和消息消费者调用同一关单服务。
- 支付成功和拒单退款各写一条普通订单事件，由三个组独立消费。积分组和销售组各自开启事务，调用 `PaymentLookup.lock` 读取订单及支付事实。任一组故障不会回滚已提交的支付或其他组的结果。[支付事件与反向补偿](17-payment-events.md)
- 订单通知由 WebSocket 提供。商家工作台还通过 `PendingOrderService` 查询本店 PAID 摘要，即使推送遗漏也能发现未处理订单。见[投递与监控](08-rocketmq-reliability.md)和[漏单补查](09-websocket.md)。
- Application 表列、Redis 键、MQ 名称或事件结构改变时，应协调迁移与消息排空。当前 Compose 为单节点中间件演示部署。
