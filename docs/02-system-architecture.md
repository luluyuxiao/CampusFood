# 系统架构

CampusFood 在一个 Spring Boot 进程中组织身份、菜单、订单、优惠券、消息和实时通信模块。浏览器通过 Vite 或 Nginx 同源代理访问 HTTP 与 WebSocket。订单与库存可以在一个 MySQL 事务内提交，部署只有一个后端制品。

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
    Redis --> Relay[Stream 中继]
    Mysql --> Outbox[Outbox 中继]
    Relay --> MQ[(RabbitMQ)]
    Outbox --> MQ
    MQ --> Consumer[消费者]
    Consumer --> Mysql
    Consumer --> Redis
    Redis -.实时事件.-> WS
```

| 模块 | 入口 | 持久事实或主要机制 |
|---|---|---|
| auth | `AuthController`、`AuthWebConfig`、`EmployeeController` | MySQL 账号、BCrypt、JWT、Redis 会话 |
| catalog | `CatalogController`、`CatalogAdminController` | MySQL 菜单、Redis 元数据、Redisson 回填锁 |
| order | `OrderController`、`OrderService`、`OrderExpiryScanner` | MySQL 状态、订单快照、库存条件更新 |
| coupon | `CouponController`、`CouponAdminController`、`CouponClaimTransactions` | Redis 准入与 Stream、MySQL 券和申请结果 |
| messaging | `OutboxService`、`OutboxRelay`、`MessageConsumers` | Outbox、Confirm、DLX、死信恢复 |
| websocket | `SocketConfig`、`OrderSocket` | Redis Pub/Sub 和单实例本地连接表 |

Controller 接收 DTO 并调用 Service，Mapper 使用参数化 SQL 访问 MySQL。数据库约束承担库存和领取的最后一道校验。HTTP 保存业务结果，后台调度器和消费者处理延迟工作，浏览器遇到推送缺口时重新查询订单。

访问模式与技术取舍：

- MySQL 内事务适用于订单、库存、优惠券和 Outbox 同库变更。服务拆分会把该路径变成跨组件补偿协议，也增加演示部署的运维面。
- Redis 用于菜单读取、会话、秒杀准入和跨实例通知。菜单在 Redis 故障时回源，登录态与秒杀资格需要 Redis 配合。
- RabbitMQ 处理延迟、投递确认和重送。仅用定时数据库扫描可覆盖订单超时，消息通路减少轮询的等待时间并承载解耦的通知与领取任务。
- 订单反复读取都由 REST 支持。WebSocket 减少客户端主动轮询频率。
- Application 表列、Redis 键、MQ 名称或事件结构改变时，应协调迁移与消息排空。当前 Compose 为单节点中间件演示部署。
