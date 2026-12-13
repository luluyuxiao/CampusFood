# 部署与运行

## 准备

整套环境可用 Docker Compose。使用本机开发时需要 Java 21、Maven 3.9、Node.js 22.12 以上及 npm。JMeter 计划在 5.6.3 上执行。查看 `compose.yaml` 的默认映射端口，包括网页 8081、API 8080、MySQL 13306、Redis 16379、RocketMQ gRPC Proxy 18081。可以在 `.env` 中修改映射。

```bash
./scripts/init-dev-env.sh
docker compose config --quiet
docker compose up -d --build --wait
docker compose ps
curl -fsS http://127.0.0.1:8080/actuator/health
```

访问 [应用](http://localhost:8081/)、[管理端](http://localhost:8081/admin)、[Swagger UI](http://localhost:8080/swagger-ui.html)。演示环境初次启动时，`DemoData` 事务写入商家、管理员、菜单和限量活动。管理员账号是 `admin`，密码从本地 `.env` 读取。初次启动后重新运行脚本沿用既有配置，数据初始化的标记使重启保留原有订单与库存。使用普通用户注册开始点餐。

MySQL、Redis AOF 和 RocketMQ Broker 数据位于 Docker 命名卷。停止服务使用 `docker compose stop`。持久卷随部署保留，重新构建前后端可继续使用既有数据。应用启动时由 Flyway 校验并迁移 MySQL。不同验证环境使用不同 Compose 项目或独立 schema，避免共享数据。

## 已部署版本切换

停止旧版新业务写入，保留旧消费者及中继直到已受理的领券和待发送通知完成。在旧 RabbitMQ 管理页核对订单通知、超时、重试和死信队列的 ready/unacked 数量，等待旧中继认领的订单 Outbox 任务完成或恢复租约。对账旧领取记录并处理未决的人工补偿。对于已投递仍在旧延迟队列的待支付订单，记录订单号及截止时间，在切换后用数据库扫描和订单状态逐笔核对。备份数据库、Redis 和旧 Broker 卷后停止旧应用及其消息进程。新版直接复用原 MySQL 与 Redis 部署，Flyway 追加迁移；已有待支付订单由数据库扫描按原截止时间关单。重放入口保留原订单事件 ID。运行以上 Compose 命令初始化 RocketMQ，验证订单状态与通知后开放流量。旧 RabbitMQ 卷保留用于对账。[领券切换和清理](06-coupon-seckill.md)

## 库存流水从 V4 升级至 V5

1. 先暂停旧应用的下单、调库存等写入口，停止所有旧后端实例，使超时消费者和扫描器也停止写入。保留 MySQL 数据卷、订单与消息，备份数据库。在这一时间点保存两张商品表的 `merchant_id, id, stock`，区分 DISH 和 SETMEAL。
2. 启动新版后端。Flyway V5 一次读取两张商品表，为每个已有 SKU 生成一笔 `OPENING_BALANCE`。先核对每个店铺和 SKU 的期初数量与停写时的快照，再开放业务。新建商品记为 `PRODUCT_CREATED`。切换后到期的订单可能立即被扫描回补，核对期初应使用流水中的 `stock_after`。
3. 旧待支付订单的预留已经计入期初。仍可按原截止时间支付或取消，取消从已保存的订单明细恢复份数。切换完成后，所有库存写入均通过新版服务，以便每次变更产生流水。

## 从 V5 升级支付统计

本次升级需要短暂停写。V6 在原库中建表并回填一次历史数据。全新库由 Flyway 顺序执行所有迁移。已有更早版本的库先阅读前面的领券、消息和库存切换步骤。

1. 暂停入口流量，停止所有旧后端、IDEA 启动的实例、中继、消费者和手工写库任务。Compose 部署在原项目目录执行 `docker compose stop frontend backend`。保留原数据库、Redis 和 Broker 数据卷，备份 MySQL 并核对备份可用。切换期间避免新旧消费者混跑。
2. 在原库执行下列只读检查，正常应无返回行。若有异常先核实订单、金额、退款时间和明细，再升级。

```sql
SELECT o.id FROM orders o LEFT JOIN payment_record p ON p.order_id = o.id
WHERE NOT (o.paid_at <=> p.paid_at)
   OR (p.order_id IS NULL AND o.status NOT IN ('PENDING_PAYMENT','CANCELLED'))
   OR (p.order_id IS NOT NULL AND (
       o.total <> p.amount OR o.status = 'PENDING_PAYMENT'
       OR (p.status = 'REFUNDED') <> (o.status = 'CANCELLED')
       OR (p.status = 'REFUNDED') <> (p.refunded_at IS NOT NULL)
       OR NOT EXISTS (SELECT 1 FROM order_detail d WHERE d.order_id = o.id)));
```

3. 沿用原 `.env` 和 Compose 项目名。先启动依赖。已有部署可显式重跑一次初始化脚本，确认两个主题、三个消费组均成功。首次启动一个新版后端，等待 Flyway V6 完成再开放流量。

```bash
docker compose up -d --build --wait mysql redis rocketmq
docker compose run --rm --no-deps rocketmq-init
docker compose up -d --build --wait backend
docker compose logs --tail=100 backend
```

4. 在同一库核对下列结果。第一行两组数字应各自相等，后四次查询分别对比按商家和原支付日汇总的单量与净额、按 SKU 汇总的份数。已全退的零值行不参与对比。积分正负两笔按原支付及退款时间保存，退款后净额为零。未付款订单仍由原超时流程管理。

```sql
SELECT (SELECT COUNT(*) FROM payment_record) AS payments,
       (SELECT COUNT(*) FROM sales_order_record) AS records,
       (SELECT COALESCE(SUM(FLOOR(amount)),0) FROM payment_record WHERE status='SUCCEEDED') AS expected_points,
       (SELECT COALESCE(SUM(delta),0) FROM points_ledger) AS actual_points;
SELECT o.merchant_id, DATE(p.paid_at + INTERVAL 8 HOUR) AS sales_date,
       COUNT(*) AS paid_orders, SUM(p.amount) AS revenue
FROM payment_record p JOIN orders o ON o.id=p.order_id
WHERE p.status='SUCCEEDED' GROUP BY o.merchant_id, sales_date ORDER BY 1,2;
SELECT merchant_id, sales_date, paid_orders, revenue
FROM merchant_daily_sales WHERE paid_orders>0 ORDER BY 1,2;
SELECT o.merchant_id, DATE(p.paid_at + INTERVAL 8 HOUR) AS sales_date,
       d.item_type, d.item_id, SUM(d.quantity) AS quantity
FROM payment_record p JOIN orders o ON o.id=p.order_id JOIN order_detail d ON d.order_id=o.id
WHERE p.status='SUCCEEDED' GROUP BY o.merchant_id, sales_date, d.item_type, d.item_id ORDER BY 1,2,3,4;
SELECT merchant_id, sales_date, item_type, item_id, quantity
FROM merchant_daily_item_sales WHERE quantity>0 ORDER BY 1,2,3,4;
```

5. 确认三组均已连接，检查后端日志和管理员「消息补偿」。执行 `docker compose up -d --build --wait frontend` 启动新版页面，验证一笔订单的积分、销售和通知后恢复流量。使用本机开发方式时，在第 3 步依赖就绪后改用下文的 Maven 和 Vite 命令。

迁移不要求重投历史事件。旧归档及已生成的旧订单重放任务归订单组。未完成的正常消息仍可投递，已回填记录由业务键防重。MySQL DDL 可能单独提交，若升级中断请保持停写，核对 Flyway 历史和备份，确认实际已执行的语句后再恢复。不要手工重复执行回填或清空卷。[支付事件设计与核验](17-payment-events.md)

## 从 V6 升级订单提醒与消息投递

V7 为 orders 增加按本店、状态、支付时间、ID 查询的索引。V8 为 message_outbox 增加虚拟列及到期扫描索引。两次迁移都保留已有数据和任务，业务表较大时应提前评估索引构建时间和 DDL 锁等待。先备份，安排维护时段，停止旧应用实例及 IDE 中的中继，沿用原 Compose 项目和数据卷。

```bash
docker compose config --quiet
docker compose stop frontend backend
docker compose up -d --build --wait
docker compose logs --tail=100 backend
curl -fsS http://127.0.0.1:8080/actuator/metrics/campusfood.outbox.due
```

核对 Flyway V7、V8 均成功，启动后观察到期任务与最老等待时间。保留旧租约，等到期后由中继重领。不要批量改回 PENDING 或手动清除令牌。Compose 的后端停机宽限为 2 分钟，留出发送任务收尾、三组 SDK 客户端关闭和数据库资源释放时间。若从 V5 或更早版本升级，还需先按上文完成停写和历史数据核对。

下表各项可在 `.env` 中覆盖，Spring 属性相对于 `campusfood`。Compose 重新创建后端后生效。本机 Maven 或 IDEA 启动时把变量加载到应用进程。三个提醒参数由摘要响应下发，无需修改 Vue 构建参数。

| 环境变量 | Spring 属性 | 默认值 | 用途 |
|---|---|---|---|
| `OUTBOX_IDLE_MS` | `messaging.outbox-delay-ms` | `500` | 空闲或本轮未取满时等待的毫秒数，至少 10。沿用原 Spring 属性，满批且有容量时不等待 |
| `OUTBOX_BATCH_SIZE` | `messaging.batch-size` | `8` | 每批上限，实际还受可用发送许可限制 |
| `OUTBOX_LEASE_SECONDS` | `messaging.lease-seconds` | `30` | 认领有效期。需覆盖正常网络调用、写回与调度延迟，太短会导致不必要的重领 |
| `OUTBOX_MAX_ATTEMPTS` | `messaging.max-attempts` | `8` | 自动投递次数上限，耗尽转 DEAD，管理员可核对后重试 |
| `OUTBOX_CORE_POOL_SIZE` | `messaging.core-pool-size` | `4` | 核心线程数，不得超过最大发送线程数 |
| `OUTBOX_MAXIMUM_POOL_SIZE` | `messaging.maximum-pool-size` | `8` | 最大发送线程数，同时也是并发许可总数 |
| `OUTBOX_QUEUE_CAPACITY` | `messaging.queue-capacity` | `16` | 有界交接队列长度，不能用于放大认领量 |
| `OUTBOX_KEEP_ALIVE_SECONDS` | `messaging.keep-alive-seconds` | `60` | 超过核心数量的空闲线程回收秒数 |
| `OUTBOX_THREAD_NAME_PREFIX` | `messaging.thread-name-prefix` | `outbox-sender-` | 发送线程名前缀，便于线程转储排障 |
| `OUTBOX_METRICS_INTERVAL_MS` | `messaging.metrics-interval-ms` | `15000` | 采集一次数据库积压快照的间隔，至少 1000 毫秒 |
| `ORDER_OVERDUE_AFTER_SECONDS` | `order.overdue-after-seconds` | `60` | 从真实支付时间起算的待接单超时阈值，单位秒 |
| `ORDER_REMINDER_INTERVAL_SECONDS` | `order.reminder-interval-seconds` | `60` | 同一标签页超时提醒冷却秒数 |
| `ORDER_POLL_INTERVAL_SECONDS` | `order.poll-interval-seconds` | `10` | 前台可见且在线时补查间隔，单位秒 |

线程数量和队列长度取正整数，线程名前缀非空。默认最大并发 8，避免所有发送结果同时写回时用完默认 16 个 Hikari 连接。连接池还服务于业务、消费和定时检查，未给任何模块独占预留连接。调参应先核查发送时长、数据库连接等待、重试次数和队列长度。[投递指标与恢复步骤](08-rocketmq-reliability.md) · [商家提醒规则](09-websocket.md)

## 使用本机已构建的后端 JAR

容器构建阶段的 Maven 下载遇到网络故障时，可以先在宿主机验证并生成 `backend/target/campusfood.jar`，再用该 JAR 构建相同的运行镜像。前端仍通过 Dockerfile 构建。

```bash
mvn -f backend/pom.xml verify
BACKEND_ARTIFACT_STAGE=local-jar docker compose up -d --build --wait
```

初次 Docker 构建仍需取得基础镜像。两种方式使用同一个 Java 运行镜像、配置和健康检查。

## 本机开发

```bash
docker compose up -d --build --wait mysql redis namesrv rocketmq
set -a
. ./.env
set +a
mvn -f backend/pom.xml spring-boot:run
```

另一个终端运行 `npm --prefix frontend ci` 和 `npm --prefix frontend run dev`。后端端口变化时给前端设置 `API_PROXY_TARGET`。使用前端代理时，WebSocket 保留带端口的 Host 供同源校验。

## 配置与诊断

| 配置 | 作用 |
|---|---|
| `JWT_SECRET`、`AUTH_TTL` | 签名和会话生命周期，签名密钥至少 32 字节，多实例共用 |
| `DB_URL`、`DB_USERNAME`、`DB_PASSWORD` | 数据库连接与时区，MySQL 会话采用 UTC |
| `REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD` | 会话、菜单缓存、热销榜、通知和领券滑动窗口限流 |
| `ROCKETMQ_ENDPOINTS`、`ROCKETMQ_PROXY_PORT` | 宿主开发默认连接 127.0.0.1:18081，容器内使用 rocketmq:8081 |
| `rocketmq-init` 的 `ROCKETMQ_CONSUMER_RETRIES` | Compose 为订单、积分、销售三组各设置 16 次 Broker 重试。有效业务消息第 5 次处理仍失败时应用尝试归档 |
| `COUPON_RATE_WINDOW_MS`、`COUPON_RATE_MAX_REQUESTS` | 同用户同活动窗口时长和请求上限，默认 10 秒允许 5 次 |
| `COUPON_ACTIVITY_RATE_ENABLED`、`COUPON_ACTIVITY_RATE_WINDOW_MS`、`COUPON_ACTIVITY_RATE_MAX_REQUESTS` | 活动共享窗口，默认开启，1000 毫秒 200 次。所有实例使用同一 Redis 和相同配置 |
| `COUPON_SOLD_OUT_ENABLED`、`COUPON_SOLD_OUT_TTL_SECONDS` | 售罄只读查询提示，默认开启，有效期 30 秒。关闭后走原 MySQL 事务 |
| `CATALOG_CACHE_ENABLED` | JMeter 详情基线可以关闭菜单缓存；生产默认开启 |
| `ORDER_PAYMENT_WINDOW_SECONDS` | Compose 中新订单的支付窗口，默认 900 秒，对应 Spring 配置 `campusfood.order.payment-window-seconds`。独立演示可设为 60 秒 |
| `DEMO_ENABLED`、`DEMO_ADMIN_PASSWORD` | opt-in 初始演示数据和管理员凭据 |

`/actuator/health` 便于检查连接；`/actuator/metrics` 提供 `campusfood.catalog.*`、`campusfood.coupon.*`、`campusfood.rocket.*` 和订单扫描指标。API 管理端的消息补偿页面按商家展示失败记录。发布端与消费端状态的含义见 [消息可靠性](08-rocketmq-reliability.md)。

发布到共享环境前，关闭演示初始化，使用部署方审核过的身份与菜单数据、自有凭据、TLS 和访问控制。当前 Compose 把基础设施和 Actuator 绑定到本机回环。Redis 的 AOF 每秒刷盘和 RocketMQ 单节点持久卷适合本地演示，正式服务需要结合恢复目标设置备份和冗余。
