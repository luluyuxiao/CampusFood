# 校园美食汇 CampusFood

校园点餐与商家管理平台。用户可以浏览菜单、领券、下单、模拟付款并查看备餐进度。商家可以维护菜单和库存、处理订单、发布优惠券活动、查看统计与处理失败消息。

## 本地运行

需要 Docker 与 Docker Compose。以下命令生成本地凭据和演示数据配置。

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

## 开发与验证

```bash
docker compose up -d --wait mysql redis rabbitmq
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

[系统架构](docs/02-system-architecture.md) · [数据库](docs/03-database-design.md) · [身份认证](docs/04-authentication.md) · [菜单缓存](docs/05-cache-design.md) · [优惠券秒杀](docs/06-coupon-seckill.md) · [订单状态机](docs/07-order-lifecycle.md) · [消息可靠性](docs/08-rabbitmq-reliability.md) · [实时通信](docs/09-websocket.md) · [部署](docs/12-deployment-guide.md) · [面试问答](docs/13-interview-questions.md) · [开发进度](docs/14-development-progress.md)
