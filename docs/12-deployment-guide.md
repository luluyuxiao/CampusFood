# 部署与运行

## 准备

整套环境可用 Docker Compose。使用本机开发时需要 Java 21、Maven 3.9、Node.js 22.12 以上及 npm。JMeter 计划在 5.6.3 上执行。查看 `compose.yaml` 的默认映射端口，包括网页 8081、API 8080、MySQL 13306、Redis 16379、AMQP 25672、RabbitMQ 管理 25673。可以在 `.env` 中修改映射。

```bash
./scripts/init-dev-env.sh
docker compose config --quiet
docker compose up -d --build --wait
docker compose ps
curl -fsS http://127.0.0.1:8080/actuator/health
```

访问 [应用](http://localhost:8081/)、[管理端](http://localhost:8081/admin)、[Swagger UI](http://localhost:8080/swagger-ui.html)。演示环境初次启动时，`DemoData` 事务写入商家、管理员、菜单和限量活动。管理员账号是 `admin`，密码从本地 `.env` 读取。初次启动后重新运行脚本沿用既有配置，数据初始化的标记使重启保留原有订单与库存。使用普通用户注册开始点餐。

MySQL、Redis AOF 和 RabbitMQ 数据位于 Docker 命名卷。停止服务使用 `docker compose stop`。持久卷随部署保留，重新构建前后端可继续使用既有数据。应用启动时由 Flyway 校验并迁移 MySQL。不同验证环境使用不同 Compose 项目或独立 schema，避免共享数据。

## 使用本机已构建的后端 JAR

容器构建阶段的 Maven 下载遇到网络故障时，可以先在宿主机验证并生成 `backend/target/campusfood.jar`，再用该 JAR 构建相同的运行镜像。前端仍通过 Dockerfile 构建。

```bash
mvn -f backend/pom.xml verify
BACKEND_ARTIFACT_STAGE=local-jar docker compose up -d --build --wait
```

初次 Docker 构建仍需取得基础镜像。两种方式使用同一个 Java 运行镜像、配置和健康检查。

## 本机开发

```bash
docker compose up -d --wait mysql redis rabbitmq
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
| `REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD` | 会话、菜单缓存、通知和优惠券准入 |
| `RABBITMQ_HOST`、`RABBITMQ_PORT`、`RABBITMQ_USERNAME`、`RABBITMQ_PASSWORD` | 异步任务、死信与通知 |
| `CATALOG_CACHE_ENABLED` | JMeter 详情基线可以关闭菜单缓存；生产默认开启 |
| `campusfood.order.payment-window-seconds` | 默认 900 秒，集成测试可用 Spring 参数缩短 |
| `DEMO_ENABLED`、`DEMO_ADMIN_PASSWORD` | opt-in 初始演示数据和管理员凭据 |

`/actuator/health` 便于检查连接；`/actuator/metrics` 提供 `campusfood.catalog.*`、`campusfood.coupon.*`、`campusfood.rabbit.*` 和订单扫描指标。API 管理端的消息补偿页面按商家展示失败记录。发布端与消费端状态的含义见 [消息可靠性](08-rabbitmq-reliability.md)。

发布到共享环境前，关闭演示初始化，使用部署方审核过的身份与菜单数据、自有凭据、TLS 和访问控制。当前 Compose 把基础设施和 Actuator 绑定到本机回环。Redis 的 AOF 每秒刷盘和 RabbitMQ 单节点持久卷适合本地演示，正式服务需要结合恢复目标设置备份和冗余。
