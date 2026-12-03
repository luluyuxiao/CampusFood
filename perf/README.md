# JMeter 压测

使用 JMeter 5.6.3、Java 21 和 Python 3。应用和中间件启动后，在隔离的演示数据库运行。领券和下单会创建实际账号、券或库存测试数据。每次写入压测使用新目录和独立活动或菜品。

## 一次运行

`products` 使用已上架菜品。下面的下单示例创建一个可售 20 份的菜品和 40 个已加购用户。将场景切换到 `coupon` 会发布库存 20 张的活动，并预热 Redis。环境变量 `PERF_ADMIN_USERNAME` 和 `PERF_ADMIN_PASSWORD` 用于建立隔离测试数据。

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
- 提交订单后的核验应在支付截止前运行。脚本校验实际待支付订单数、商品余量及用户重复提交结果。优惠券核验等待异步处理后对比持久库存和用户券。领券接口当次延迟用于衡量准入和异步受理，可另记领取结果落库时间。
- 详情缓存对照应使用相同菜品、线程数、轮数与预热方式，并记录后端配置、MySQL 查询、Redis 命令和 RabbitMQ 队列情况。

使用 `./perf/snapshot.sh <compose-project>` 在压测前、结束时及异步任务稳定后采集中间件计数。
