# 校园美食汇 CampusFood

校园点餐与商家管理平台。学生可以浏览菜单和今日热销榜、领券、下单、模拟付款、查询积分并出示取餐码。商家可以维护菜单和库存、处理订单、发布优惠券活动、查看经营概览与处理失败消息。

## 本地运行

需要 Docker 与 Docker Compose。首次运行时以下命令生成本地凭据和演示数据配置。已有 V5 数据库请先按[支付统计升级步骤](docs/12-deployment-guide.md#从-v5-升级支付统计)停写、备份和核对历史数据。

```bash
./scripts/init-dev-env.sh
docker compose up -d --build --wait
```

- [用户端](http://localhost:8081/)可直接浏览菜单，注册后点餐。
- [商家管理](http://localhost:8081/admin)使用账号 `admin`，密码为本地 `.env` 中的 `DEMO_ADMIN_PASSWORD`。
- [Swagger UI](http://localhost:8080/swagger-ui.html)可查看和调用 API。
- [Actuator 健康检查](http://localhost:8080/actuator/health)提供依赖状态。

菜品、套餐、券活动及初始管理员由演示初始化写入 MySQL。演示支付记录在本地生成。

如果容器内 Maven 下载受阻，可[使用本机已构建的 JAR](docs/12-deployment-guide.md#使用本机已构建的后端-jar)启动整套 Compose。

## 从午餐券走到取餐核销

1. 学生在用户端注册，进入「优惠券」领取演示的满 20 减 5 午餐券。「我的优惠券」立即显示可用。
2. 把番茄牛腩饭加入购物车，结算时选择午餐券。提交订单，确认模拟支付。
3. 在另一个标签页登录商家端，在「订单管理」打开该订单，依次接单、制作完成。学生订单页收到待取餐提醒后点击「出示取餐码」。
4. 商家进入「取餐核销」，用扫码枪输入、粘贴学生展示的凭据，或读取二维码截图，点击「核销取餐码」。同码重扫显示已取餐。

已有旧版数据的环境，请先完成[旧领券请求排空](docs/06-coupon-seckill.md)及[订单消息切换](docs/08-rocketmq-reliability.md)，再启动新版。

## 商家怎样发现漏掉的新订单

1. 商家登录后留在「菜品与套餐」页面。在另一个标签页用学生账号下单并模拟支付。商家应收到新订单提示，「订单管理」角标显示本店已付款待接单总数。
2. 保持商家页面可见，先不接单。支付满 60 秒后，下一次摘要补查会显示超时横幅和最长等待时间。点击横幅进入 `/admin/orders?status=PAID`，可直接处理待接单。超时只提醒，不会取消已支付订单。
3. 工作台每 10 秒补查一次，断线恢复或重新可见时立即安排补查。持续未处理的超时订单按 60 秒冷却合并提醒。接单或拒单后刷新角标。用户退出后停止补查。

订单事件由独立 Outbox 线程池投递，默认一批最多 8 条，先预留发送能力再认领。空闲等待 500 毫秒，投递结果受租约令牌保护。已有 V6 库由 Flyway 追加 V7、V8，保留历史订单和消息。[投递机制和监控](docs/08-rocketmq-reliability.md) · [提醒与补查](docs/09-websocket.md) · [配置和升级](docs/12-deployment-guide.md#从-v6-升级订单提醒与消息投递)

在没有其他待接单的独立演示环境运行以下命令。需要 Docker、本机 Chrome 和可用的番茄牛腩饭。浏览器脚本创建两笔真实演示订单，拦截一笔推送，等待两轮提醒，然后接单一笔、拒单一笔。默认要等待两分钟以上。

```bash
mvn -f backend/pom.xml -Dtest=OutboxRelayIT test
set -a
. ./.env
set +a
npm --prefix frontend ci
npm --prefix frontend run test:pending-orders
```

## 看一笔支付如何影响积分和销量

1. 在演示商家用学生账号领取满 20 减 5 的券，购买 2 份番茄牛腩饭。原价 45.60 元，模拟支付 40.60 元。支付订单、流水、用券和一条支付 Outbox 一起提交。
2. 打开「个人信息」查看「我的积分」增加 40 分。菜单首页的「今日热销榜」中该菜销量增加 2 份，可以点进详情或直接加购。商家「经营概览」的今日净营业额增加 40.60 元，有效支付订单量增加 1。三个 RocketMQ 消费组各自处理，数据可能稍后显示。
3. 验证退款时请在接单前点「拒单」。个人中心会保留 +40 和 −40 两条明细，净营业额、有效支付订单量和销量按原支付日冲回。普通接单取餐流程照旧。
4. 管理员在「消息补偿」筛选失败消息，可查看所属组、订单及原因，并只重放该组。详见[支付事件设计](docs/17-payment-events.md)和[接口说明](docs/api-contract.md#积分与销售统计)。

本地 Chrome 验收脚本使用单独注册的学生账号和演示菜单，每次真实创建一笔测试订单并拒单退款。请在独立演示环境运行，确保活动、餐品和库存可用。第二条脚本命令特意推迟支付 HTTP 回执，检查 WebSocket 先到时的提示去重。

```bash
set -a
. ./.env
set +a
npm --prefix frontend ci
npm --prefix frontend run test:payment-events
PAYMENT_WS_FIRST=1 npm --prefix frontend run test:payment-events
```

## 午餐券的限流和售罄重试

默认每个学生在同一活动中 10 秒最多请求 5 次。同一活动所有学生共享每秒 200 次的滑动窗口。两级超限都返回 429，页面按服务端提示区分个人频繁和活动拥挤。MySQL 同步扣库存、插入用户券。售罄时 Redis 记录 30 秒提示，后续请求先查本人券和活动状态，已领取学生重试仍能拿到原券。

在 `.env` 设置 `COUPON_ACTIVITY_RATE_ENABLED=false` 或 `COUPON_SOLD_OUT_ENABLED=false` 可以分别关闭两项优化，重新执行 `docker compose up -d --build --wait` 生效。两项都关闭可复现原用户限流路径。参数及故障策略见[领券流程与配置](docs/06-coupon-seckill.md)，阈值选择见[实测报告](docs/11-performance-report.md)。

只运行领券专项测试时需启动 Docker。

```bash
mvn -f backend/pom.xml -Dtest=CouponRedisIT,CouponClaimsMysqlIT test
```

## 查一道菜的库存为什么变了

商家登录后进入「菜品与套餐」，搜索商品并点击该行的「库存明细」。普通员工和管理员都能查看本店商品的变动原因、份数、余额、操作人及关联订单。管理员通过「调整库存」输入正数补货或负数盘减。已有 V4 数据的部署先按[库存期初迁移步骤](docs/12-deployment-guide.md#库存流水从-v4-升级至-v5)切换。

在演示环境可用 Chrome 复现一次响应丢失。下面的命令让新订单在 60 秒后超时。脚本通过页面新建一道 100 份的菜，购买 2 份，拦截后端已经提交的成功响应，刷新购物车并点「确认上次提交」。随后等待超时、重复取消，再以管理员身份盘减 3 份。最终应看到 97 份库存及 4 条流水。

```bash
./scripts/init-dev-env.sh
ORDER_PAYMENT_WINDOW_SECONDS=60 docker compose up -d --build --wait
set -a
. ./.env
set +a
npm --prefix frontend ci
npm --prefix frontend run test:stock-ledger
```

脚本默认访问 `http://localhost:8081`，自定义端口时设置 `JOURNEY_WEB_URL`。可通过 `INVENTORY_STAFF_USERNAME`、`INVENTORY_STAFF_PASSWORD` 指定本店普通员工验证分页，通过 `INVENTORY_OTHER_USERNAME`、`INVENTORY_OTHER_PASSWORD` 指定另一家店的员工验证跨店访问。常规启动的支付窗口为 15 分钟。[数据库验收与复核 SQL](docs/10-concurrency-testing.md#库存流水和下单重试)

## 开发与验证

```bash
docker compose up -d --build --wait mysql redis rocketmq
set -a
. ./.env
set +a
mvn -f backend/pom.xml spring-boot:run
```

在另一个终端进入 `frontend`，运行 `npm ci` 和 `npm run dev`。Vite 默认在 5173 端口代理后端的 HTTP 和 WebSocket。

```bash
mvn -f backend/pom.xml verify
npm --prefix frontend run build
```

Testcontainers 会在可访问 Docker 的环境中执行真实服务测试。[并发与故障测试](docs/10-concurrency-testing.md)记载额外的 MySQL 测试入口。[JMeter 复现步骤](perf/README.md)和[实测报告](docs/11-performance-report.md)包含负载、环境与结果。

## 技术文档

[系统架构](docs/02-system-architecture.md) · [数据库](docs/03-database-design.md) · [身份认证](docs/04-authentication.md) · [菜单缓存](docs/05-cache-design.md) · [优惠券秒杀](docs/06-coupon-seckill.md) · [订单状态机](docs/07-order-lifecycle.md) · [消息可靠性](docs/08-rocketmq-reliability.md) · [实时通信](docs/09-websocket.md) · [部署](docs/12-deployment-guide.md) · [面试问答](docs/13-interview-questions.md) · [开发进度](docs/14-development-progress.md)

### 浏览器验收

安装本机 Google Chrome，启动含演示数据的服务，在仓库根目录执行以下命令。脚本会注册测试学生，使用演示餐品和优惠券，在学生与商家窗口完成一次真实订单。

```bash
set -a
. ./.env
set +a
npm --prefix frontend ci
npm --prefix frontend run test:journey
```

Vite 开发服务可设置 `JOURNEY_WEB_URL=http://localhost:5173`。同步发券的 HTTP 和页面点击压测使用独立的新活动。[负载验证](perf/README.md) · [简历亮点与六个追问](docs/13-interview-questions.md)
