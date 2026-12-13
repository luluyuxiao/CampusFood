# 仓库结构

- `backend/` 是 Maven 构建的 Spring Boot 模块化单体，启动时运行 Flyway。
- `com.campusfood` 下的 `auth`、`catalog`、`order`、`coupon`、`points`、`sales` 和 `messaging` 各用 `controller`、`service`、`mapper`、`model` 子包组织代码。实时连接与握手在 `websocket`，公共配置和响应结构在 `common`。
- `frontend/` 提供 Vue 用户端及管理端。开发由 Vite 代理，部署由 Nginx 代理。
- `compose.yaml` 声明应用、MySQL、Redis、RocketMQ NameServer、Broker/Proxy 和主题初始化任务；`scripts/` 放可重复执行的开发或验证入口。
- `perf/` 包含 JMeter 计划、同步领券夹具和分组延迟汇总，并保留旧版 Stream 与 RabbitMQ 的基准结果。浏览器领取时间与全旅程测试入口在 `frontend/scripts/`。
- `deploy/rocketmq/` 定义单节点 Broker 配置及主题、消费组初始化。`backend/src/main/resources/db/migration/` 的 V4 为订单增加取餐凭据摘要、有效期和核销审计。
- V7 为商家待接单查询建立订单索引，V8 为 Outbox 添加可认领状态标记和到期索引。`messaging/OutboxSettings`、`messaging/mapper/OutboxMapper`、`messaging/service/OutboxRelay` 负责容量配置、批量认领、独立发送及积压采样。并发及故障测试见 `messaging/service/OutboxRelayIT`。[投递设计](../docs/08-rocketmq-reliability.md)
- `order/controller/OrderController`、`order/service/PendingOrderService`、`order/mapper/OrderMapper` 提供本店待接单摘要。前端 `composables/pendingOrders.ts` 与 `orderConnection.ts` 共用 `stores/realtime.ts`，`AdminLayout.vue` 展示角标及横幅，`OrdersView.vue` 处理 PAID 路由。浏览器验收见 `frontend/scripts/test-pending-orders.mjs`。[商家补查机制](../docs/09-websocket.md)
- `V6__payment_projections.sql` 回填积分、订单统计、商家及商品日汇总，并为消息归档与重放补充组名。`messaging/service/MessageConsumers` 分派三个独立消费组。`order/service/PaymentLookup` 为积分与销售事务锁定同一份支付事实。[支付事件设计](../docs/17-payment-events.md)
- `points/service/PointsService` 管理积分流水，`sales/service/SalesService` 维护销售日统计。`RankingService` 与 `RankingCache` 提供经营概览和学生热销榜。前端组件为 `PointsLedger.vue`、`DailyRanking.vue`，刷新逻辑在 `composables/paymentSummary.ts`。
- 后端验收入口有 `PaymentProjectionMySqlIT`、`sales/service/RankingIT`、`CampusFoodIT` 和消息模块单测。`frontend/scripts/test-payment-events.mjs` 通过 Chrome 验证扣券支付、双端提醒、积分、销量、拒单和冲回。
- `docs/` 保存模块技术文档、业务验收和已执行验证的记录。接口与对象边界见 [接口约定](../docs/api-contract.md)。
- V5 `inventory_movement` 为菜品和套餐记录库存余额与变动。订单及菜单服务复用 `order/mapper/InventoryMapper` 写流水。`catalog/controller/CatalogAdminController` 和 `frontend/src/components/StockMovements.vue` 供商家按商品查询。`frontend/scripts/test-stock-ledger.mjs` 通过真实浏览器验收结算重试与库存明细。
- [菜单缓存和订单库存流水的本机 JMeter 实验](../docs/15-design-ab-benchmark.md)记录逐轮前后对照。对应的本地 JTL、数据库快照、对照源码和证据索引保存在 `perf/results/design-ab-20261213/`。
- `coupon/service/CouponRateLimiter` 复用单键 Lua 实现用户与活动窗口。`CouponSoldOutMarker` 处理提交后标记与失效，`CouponMapper.claimState` 只读判断重试和库存。[领券设计](../docs/06-coupon-seckill.md)说明事务与降级边界。
- `perf/compare_coupon_limits.py` 交叉执行领券对照，`perf/report_coupon.py` 从 JTL、SQL 和连接池采样生成[领券实验表](../docs/16-coupon-benchmark.md)与[逐轮 CSV](../docs/16-coupon-runs.csv)。本机原始记录在 `perf/results/coupon-opt-20261213/`。
