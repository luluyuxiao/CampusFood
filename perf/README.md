# JMeter 压测

2026 年 12 月 13 日的[菜单缓存和下单库存流水对照](../docs/15-design-ab-benchmark.md)包含同一热菜的三对短测、三对持续负载、6,144 笔成功下单的单变量对照，以及独立的并发正确性实验。本地 [JTL、日志和 SQL 证据索引](results/design-ab-20261213/artifacts.tsv)列出轮次目录、样本数和校验值。

使用 JMeter 5.6.3、Java 21 和 Python 3。应用和中间件启动后，在隔离的演示数据库运行。领券和下单会创建实际账号、券或库存测试数据。每次写入压测使用新目录和独立活动或菜品。

## 新版同步领券，48 人抢 24 张

在项目根目录操作。以下命令假设当前隔离 Compose 项目名为 `campusfood`、API 在 8080、演示管理员数据已初始化。更换项目或端口时，同时调整快照命令、夹具的 `--base` 和 JMeter 的 `-Jport`。先发布一个独立活动并创建 48 个不同的学生账号。

```sh
set -a
. ./.env
set +a
export PERF_ADMIN_USERNAME=admin PERF_ADMIN_PASSWORD="$DEMO_ADMIN_PASSWORD"
run_dir="$PWD/perf/results/sync-coupon-$(date +%Y%m%d-%H%M%S)"
python3 perf/fixtures.py prepare --scenario coupon --accounts 48 --stock 24 --output "$run_dir"
activity=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["activityId"])' "$run_dir/fixture.json")
./perf/snapshot.sh campusfood > "$run_dir/before.txt"
jmeter -n -t perf/campusfood.jmx -Jscenario=coupon -Jthreads=48 -Jramp=1 -Jloops=1 \
  -JhttpImplementation=Java -Jhost=127.0.0.1 -Jport=8080 -JactivityId="$activity" \
  -Jcsv="$run_dir/accounts.csv" -Jsample_variables=businessCode,businessStatus,userId \
  -l "$run_dir/samples.jtl" -j "$run_dir/jmeter.log"
./perf/snapshot.sh campusfood > "$run_dir/after.txt"
python3 perf/summarize.py "$run_dir/samples.jtl" | tee "$run_dir/latency.json"
python3 perf/fixtures.py verify --fixture "$run_dir/fixture.json"
```

`couponLatency.available` 统计成功用户从发出 HTTP 请求到收到已提交可用券的耗时，以请求发起近似点击时刻。`couponLatency.soldOut` 单独统计售罄响应。行锁等待使用前后快照的实例级计数差，含同一 MySQL 实例的后台工作。核验预期为领到券的账号数 24、数据库余量 0、重复买家数 0。历史 RabbitMQ 的 35.40 ms 为 202 受理和 409 售罄的混合平均耗时。

### 浏览器点击到已领取

同一套后端与前端服务启动后，另建一个满库存活动。生产构建的前端可由 Compose 提供服务，下面使用默认 HTTP 地址。运行环境需要本机 Chrome、Node.js 22.12 以上和可用的图形界面。

```sh
npm --prefix frontend ci
ui_dir="$PWD/perf/results/sync-coupon-ui-$(date +%Y%m%d-%H%M%S)"
python3 perf/fixtures.py prepare --scenario coupon --accounts 48 --stock 24 --output "$ui_dir" \
  --base http://127.0.0.1:8080
WEB_URL=http://127.0.0.1:8081 node frontend/scripts/measure-coupon.mjs "$ui_dir"
python3 perf/fixtures.py verify --fixture "$ui_dir/fixture.json"
```

脚本用夹具账号创建 48 个隔离会话，预先打开领券页，在 1 秒内依次触发按钮。每个页面分别记录点击至「已领取」或售罄提示出现时的 DOM 耗时，逐人样本保存在 `browser-latency.json`。JMeter 和浏览器各跑自己的活动、各消耗 24 张券。复核时还可用 `fixture.json` 中的活动编号查询数据库。

```sql
SELECT a.id, a.stock, COUNT(u.id) AS issued, COUNT(DISTINCT u.user_id) AS distinct_users
FROM coupon_activity a LEFT JOIN user_coupon u ON u.activity_id = a.id
WHERE a.id = ? GROUP BY a.id, a.stock;
```

## 下单与菜单场景

`products` 使用已上架菜品。下面的下单示例创建一个可售 20 份的菜品和 40 个已加购用户，使用上面配置的管理员凭据。

```sh
python3 perf/fixtures.py prepare --scenario order --accounts 40 --stock 20 --output perf/results/order-run
```

`fixture.json` 含商家 ID、菜品 ID 或活动 ID。将对应值填入 JMeter 属性。这里用菜品 ID 仅作参数说明，订单提交从购物车识别所购商品。

```sh
jmeter -n -t perf/campusfood.jmx \
  -Jscenario=order -Jhost=127.0.0.1 -Jport=8080 \
  -Jthreads=40 -Jloops=1 -Jramp=1 \
  -JmerchantId=1 -JproductId=1 \
  -Jcsv=perf/results/order-run/accounts.csv \
  -Jsample_variables=businessCode,businessStatus,userId \
  -l perf/results/order-run/samples.jtl -j perf/results/order-run/jmeter.log

python3 perf/summarize.py perf/results/order-run/samples.jtl
python3 perf/fixtures.py verify --fixture perf/results/order-run/fixture.json
```

菜品详情场景用 `-Jscenario=products` 并设置 `merchantId` 与 `productId`。领券场景用 `-Jscenario=coupon` 并设置 `activityId`。CSV 的有效数据行数应等于线程数乘每线程请求轮数。每一行只用一次。CSV 只供本次压测使用，其中的用户 Access Token 设为文件所有者可读写。

计划默认使用 JMeter Java HTTP 实现。使用 `-JhttpImplementation=HttpClient4` 可以对照另一个客户端，采样器和服务端配置保持一致。

## 结果口径

- 技术错误率包括网络错误、异常 HTTP 响应及不符合响应契约的结果。领完券及菜品售罄作为预期业务拒绝计入 `businessOutcomes`。汇总同时保留原始 HTTP 状态分布。
- QPS 以首个请求开始到最后一个请求结束的毫秒窗口计算，P95 和 P99 使用最近秩，耗时含网络。
- 提交订单后的核验应在支付截止前运行。脚本校验实际待支付订单数、商品余量及用户重复提交结果。同步领券接口在事务提交后返回用户券。汇总中的 couponLatency.available 是请求发起到收到可用券的延迟，couponLatency.soldOut 是收到售罄响应的延迟。核验通过活动查询和各账号的券包核对最终张数。
- 详情缓存对照应使用相同菜品、线程数、轮数与预热方式，并记录后端配置、MySQL 查询、Redis 命令数。

使用 `./perf/snapshot.sh <compose-project>` 在压测前后采集 MySQL 和 Redis 计数，以两次 Innodb_row_lock_waits 和 Innodb_row_lock_time 的差值记录实例级行锁等待次数和毫秒数。

## 领券消息队列对照

以下命令是旧版 RabbitMQ 压测的复现记录，需使用当时已按业务分包的旧后端和 RabbitMQ Compose 环境。历史 JTL 与汇总继续按原始标签解释。

使用 [对照补丁](coupon-mq-comparison.patch) 在临时源码副本增加同步发券、Redis Stream 直消费和事务提交时间记录。所有方式使用同一个 JAR，共用隔离的 Compose 中间件。

```sh
test_dir=$(mktemp -d)
test_project=campusfood-coupon-mq-$(date +%s)
results="$PWD/perf/results/$test_project"
mkdir -p "$test_dir/backend" "$test_dir/scripts" "$results"
cp backend/pom.xml "$test_dir/backend/"
cp -R backend/src "$test_dir/backend/"
cp scripts/init-dev-env.sh "$test_dir/scripts/"
patch -d "$test_dir" -p1 < perf/coupon-mq-comparison.patch
mvn -f "$test_dir/backend/pom.xml" -Dmaven.test.skip=true package
"$test_dir/scripts/init-dev-env.sh"
export MYSQL_PORT=33306 REDIS_PORT=36379 RABBITMQ_PORT=45672 RABBITMQ_MANAGEMENT_PORT=45673
set -a
. "$test_dir/.env"
set +a
docker compose --env-file "$test_dir/.env" -p "$test_project" up -d --wait mysql redis rabbitmq
export DB_URL="jdbc:mysql://127.0.0.1:$MYSQL_PORT/campusfood?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&characterEncoding=UTF-8"
export PERF_ADMIN_USERNAME=admin PERF_ADMIN_PASSWORD="$DEMO_ADMIN_PASSWORD"
jar="$test_dir/backend/target/campusfood.jar"
java -Xms256m -Xmx768m -jar "$jar" --server.port=18092 > "$results/mq-app.log" 2>&1 &
mq_pid=$!
```

`http://127.0.0.1:18092/actuator/health` 返回 `UP` 后，在同一终端启动同步对照。

```sh
DEMO_ENABLED=false java -Xms256m -Xmx768m -jar "$jar" --server.port=18091 \
  --campusfood.perf.direct-coupon=true --campusfood.messaging.jobs-enabled=false \
  --campusfood.messaging.listeners-enabled=false --management.health.rabbit.enabled=false \
  --spring.rabbitmq.dynamic=false --spring.rabbitmq.host=127.0.0.1 --spring.rabbitmq.port=1 \
  > "$results/direct-app.log" 2>&1 &
direct_pid=$!
```

两个应用健康后运行以下命令。默认每轮使用 96 个账号和 96 个线程，先分别预热，再执行两轮交叉对照。要复现每种方式各 1,000 次的测试，给 Python 命令添加 `--users 1000 --threads 100 --rounds 1 --settle-timeout 120`。此时每个线程发送 10 次，两个方式仍各用 96 次请求预热。运行器用 Redis 时钟校验活动窗口和库存，并写入每轮的 `activity.json`。`comparison.json` 汇总 HTTP、实际提交、库存及消息确认数据。

```sh
python3 perf/compare_coupon_mq.py --project "$test_project" --env-file "$test_dir/.env" \
  --output "$results" --direct-log "$results/direct-app.log" --mq-log "$results/mq-app.log"
kill "$direct_pid" "$mq_pid"
docker compose --env-file "$test_dir/.env" -p "$test_project" stop mysql redis rabbitmq
```

### 三组各 1,000 次请求

完成前面的环境准备，并启动同步和 RabbitMQ 后端。执行压测脚本前启动第三个后端。Redis Stream 直消费在发券事务提交后确认消息，两种异步模式使用独立的 Stream 键。

```sh
DEMO_ENABLED=false java -Xms256m -Xmx768m -jar "$jar" --server.port=18093 \
  --campusfood.perf.stream-only=true --campusfood.messaging.listeners-enabled=false \
  --management.health.rabbit.enabled=false --spring.rabbitmq.dynamic=false \
  --spring.rabbitmq.host=127.0.0.1 --spring.rabbitmq.port=1 > "$results/stream-app.log" 2>&1 &
stream_pid=$!
```

三个应用健康后运行三组对照。每组先预热 96 次，再用 100 个线程各发送 10 次正式请求。运行器核对 Redis Stream 直消费的提交与 ACK 数，以及 RabbitMQ 转发的 Confirm 数。

```sh
python3 perf/compare_coupon_mq.py --project "$test_project" --env-file "$test_dir/.env" \
  --output "$results" --direct-log "$results/direct-app.log" --mq-log "$results/mq-app.log" \
  --stream-log "$results/stream-app.log" --users 1000 --threads 100 --rounds 1 --settle-timeout 120
kill "$direct_pid" "$stream_pid" "$mq_pid"
docker compose --env-file "$test_dir/.env" -p "$test_project" stop mysql redis rabbitmq
```
