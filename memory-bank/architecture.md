# 仓库结构

- `backend/` 是 Maven 构建的 Spring Boot 模块化单体。Flyway 启动迁移，模块按 auth、catalog、order、coupon、messaging、websocket 划分。
- `com.campusfood` 下的 `auth`、`catalog`、`order`、`coupon` 和 `messaging` 各用 `controller`、`service`、`mapper`、`model` 子包组织代码。实时连接与握手在 `websocket`，公共配置和响应结构在 `common`。
- `frontend/` 提供 Vue 用户端及管理端。开发由 Vite 代理，部署由 Nginx 代理。
- `compose.yaml` 声明应用、MySQL、Redis、RocketMQ NameServer、Broker/Proxy 和主题初始化任务；`scripts/` 放可重复执行的开发或验证入口。
- `perf/` 包含 JMeter 计划、同步领券夹具和分组延迟汇总，并保留旧版 Stream 与 RabbitMQ 的基准结果。浏览器领取时间与全旅程测试入口在 `frontend/scripts/`。
- `deploy/rocketmq/` 定义单节点 Broker 配置及主题、消费组初始化。`backend/src/main/resources/db/migration/` 的 V4 为订单增加取餐凭据摘要、有效期和核销审计。
- `docs/` 保存模块技术文档、业务验收和已执行验证的记录。接口与对象边界见 [接口约定](../docs/api-contract.md)。
- V5 `inventory_movement` 为菜品和套餐记录库存余额与变动。订单及菜单服务复用 `order/mapper/InventoryMapper` 写流水。`catalog/controller/CatalogAdminController` 和 `frontend/src/components/StockMovements.vue` 供商家按商品查询。`frontend/scripts/test-stock-ledger.mjs` 通过真实浏览器验收结算重试与库存明细。
- [菜单缓存和订单库存流水的本机 JMeter 实验](../docs/15-design-ab-benchmark.md)记录逐轮前后对照。对应的本地 JTL、数据库快照、对照源码和证据索引保存在 `perf/results/design-ab-20261213/`。
