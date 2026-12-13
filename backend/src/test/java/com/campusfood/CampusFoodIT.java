package com.campusfood;

import com.campusfood.catalog.model.CatalogModels.ProductInput;
import com.campusfood.catalog.model.CatalogModels.ProductType;
import com.campusfood.catalog.service.CatalogCache;
import com.campusfood.catalog.service.CatalogService;
import com.campusfood.common.RedisKeys;
import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.model.Events;
import com.campusfood.messaging.service.OutboxService;
import com.campusfood.messaging.service.RocketPublisher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static com.campusfood.messaging.RocketConfiguration.POINTS_GROUP;
import static com.campusfood.messaging.RocketConfiguration.SALES_GROUP;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "campusfood.demo.enabled=true",
        "campusfood.order.payment-window-seconds=10",
        "campusfood.order.overdue-after-seconds=60",
        "campusfood.order.reminder-interval-seconds=60",
        "campusfood.order.poll-interval-seconds=10",
        "campusfood.order.expiry-scan-ms=300000",
        "campusfood.messaging.outbox-delay-ms=200",
        "campusfood.cache.retry-ms=250"
})
class CampusFoodIT {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.44")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true")
            .withUrlParam("allowPublicKeyRetrieval", "true");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4.8-alpine").withExposedPorts(6379);
    static final Path DEPLOY = Files.isDirectory(Path.of("deploy/rocketmq"))
            ? Path.of("deploy/rocketmq") : Path.of("../deploy/rocketmq");
    @Container
    static final GenericContainer<?> ROCKET = new GenericContainer<>("apache/rocketmq:5.3.3")
            .withCopyFileToContainer(MountableFile.forHostPath(DEPLOY.resolve("broker.conf")), "/tmp/broker.conf")
            .withCopyFileToContainer(MountableFile.forHostPath(DEPLOY.resolve("init.sh")), "/tmp/init.sh")
            .withCopyFileToContainer(MountableFile.forHostPath(DEPLOY.resolve("proxy.json")), "/tmp/proxy.json")
            .withEnv("NAMESRV_ADDR", "127.0.0.1:9876").withEnv("BROKER_ADDR", "127.0.0.1:10911")
            .withEnv("JAVA_OPT_EXT", "-Xms256m -Xmx384m -Xmn96m -XX:ActiveProcessorCount=2")
            .withCommand("bash", "-ec", """
                    cd "$ROCKETMQ_HOME/bin"
                    sh mqnamesrv &
                    sh mqbroker -n "$NAMESRV_ADDR" -c /tmp/broker.conf &
                    broker=$!
                    until (echo > /dev/tcp/127.0.0.1/10911) 2>/dev/null; do sleep 1; done
                    until sh /tmp/init.sh; do sleep 1; done
                    sh mqproxy -pm CLUSTER -n "$NAMESRV_ADDR" -pc /tmp/proxy.json &
                    until (echo > /dev/tcp/127.0.0.1/8081) 2>/dev/null; do sleep 1; done
                    echo CAMPUSFOOD_TOPICS_READY
                    wait "$broker"
                    """)
            .withExposedPorts(8081)
            .waitingFor(Wait.forLogMessage(".*CAMPUSFOOD_TOPICS_READY.*", 1))
            .withStartupTimeout(Duration.ofMinutes(3));
    static final String DEMO_PASSWORD = UUID.randomUUID().toString();
    static final String USER_PASSWORD = UUID.randomUUID().toString();
    private static final String PENDING_SUMMARY = "/admin/orders/pending-summary";

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("campusfood.messaging.endpoints", () -> ROCKET.getHost() + ":" + ROCKET.getMappedPort(8081));
        registry.add("campusfood.auth.secret", () -> DEMO_PASSWORD + USER_PASSWORD);
        registry.add("campusfood.demo.admin-password", () -> DEMO_PASSWORD);
    }

    @LocalServerPort
    int port;
    @Autowired
    ObjectMapper json;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    RocketPublisher publisher;
    @Autowired
    OutboxService outbox;
    @Autowired
    CatalogCache cache;
    @Autowired
    CatalogService catalog;
    @Autowired
    MeterRegistry metrics;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private String admin;
    private long merchantId;
    private long adminId;

    @BeforeEach
    void signIn() {
        var session = ok("POST", "/auth/login", null,
                Map.of("username", "admin", "password", DEMO_PASSWORD, "portal", "ADMIN"));
        admin = session.path("accessToken").asText();
        adminId = session.path("user").path("id").asLong();
        merchantId = ok("GET", "/catalog/merchants", null, null).get(0).path("id").asLong();
    }

    @Test
    void ordersPaymentsReviewsAndSocketsUseServerIdentity() throws Exception {
        String customer = register();
        String stranger = register();
        long dish = createDish(8);
        assertThat(call("GET", "/admin/orders", customer, null, null).status()).isEqualTo(403);
        addToCart(customer, dish);

        var merchantSocket = socket(admin);
        var userSocket = socket(customer);
        try {
            merchantSocket.socket.sendText("ping", true).join();
            assertThat(merchantSocket.inbox.messages.poll(3, TimeUnit.SECONDS)).isEqualTo("pong");

            String request = UUID.randomUUID().toString();
            JsonNode created = order(customer, request);
            long id = created.path("id").asLong();
            assertThat(order(customer, request).path("id").asLong()).isEqualTo(id);
            assertThat(created.path("total").decimalValue()).isEqualByComparingTo("13.50");
            assertThat(call("GET", "/orders/" + id, stranger, null, null).status()).isEqualTo(404);
            assertThat(ok("GET", PENDING_SUMMARY, admin, null).get("pendingCount").asLong()).isZero();

            assertThat(ok("POST", "/orders/" + id + "/pay", customer, null).path("status").asText()).isEqualTo("PAID");
            assertThat(ok("POST", "/orders/" + id + "/pay/callback", customer, null).path("status").asText()).isEqualTo("PAID");
            var pending = ok("GET", PENDING_SUMMARY, admin, null);
            assertThat(pending.get("pendingCount").asLong()).isOne();
            assertThat(pending.get("overdueCount").asLong()).isZero();
            assertThat(pending.get("overdueOrderIds").isEmpty()).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_record WHERE order_id = ?", Integer.class, id)).isEqualTo(1);
            merchantSocket.expect("NEW_ORDER", id);
            userSocket.expect("NEW_ORDER", id);

            ok("POST", "/orders/" + id + "/urge", customer, null);
            merchantSocket.expect("ORDER_URGED", id);
            transition(id, "ACCEPT");
            assertThat(ok("GET", PENDING_SUMMARY, admin, null).get("pendingCount").asLong()).isZero();
            userSocket.expect("ORDER_UPDATED", id);
            userSocket.socket.sendClose(WebSocket.NORMAL_CLOSURE, "reload").join();
            transition(id, "READY");
            var reconnected = socket(customer);
            try {
                assertThat(ok("GET", "/orders/" + id, customer, null).path("status").asText()).isEqualTo("READY");
                assertThat(call("POST", "/admin/orders/" + id + "/transition", admin, Map.of("action", "COMPLETE"), null).status())
                        .isEqualTo(400);
                assertThat(call("POST", "/orders/" + id + "/pickup-code", stranger, null, null).status()).isEqualTo(404);
                JsonNode ticket = ok("POST", "/orders/" + id + "/pickup-code", customer, null);
                Map<String, String> scan = Map.of("code", ticket.path("code").asText());
                assertThat(ok("POST", "/admin/orders/pickup/redeem", admin, scan).path("alreadyPickedUp").asBoolean()).isFalse();
                assertThat(ok("POST", "/admin/orders/pickup/redeem", admin, scan).path("alreadyPickedUp").asBoolean()).isTrue();
                reconnected.expect("ORDER_UPDATED", id);
            } finally {
                reconnected.socket.abort();
            }

            long detail = created.path("details").get(0).path("id").asLong();
            ok("POST", "/orders/" + id + "/reviews", customer,
                    Map.of("orderDetailId", detail, "rating", 5, "comment", "集成测试评价"));
            await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
                    assertThat(ok("GET", detailPath(dish), null, null).path("reviews").path(0).path("rating").asInt()).isEqualTo(5));
            ok("POST", "/auth/logout", customer, null);
            assertThat(call("GET", "/auth/me", customer, null, null).status()).isEqualTo(401);
        } finally {
            userSocket.socket.abort();
            merchantSocket.socket.abort();
        }
    }

    @Test
    void onePaymentFeedsSeparateGroupsAndReplayOnlyTargetsItsOwnArchive() throws Exception {
        String buyer = register();
        String stranger = register();
        String otherAdmin = loginOtherMerchant();
        long dish = createDish(4);
        long activity = publishActivity(1);
        long coupon = ok("POST", "/coupons/activities/" + activity + "/claim", buyer, null).path("id").asLong();
        ok("PUT", "/cart/items", buyer, Map.of("merchantId", merchantId, "type", "DISH",
                "productId", dish, "quantity", 2));
        long id = ok("POST", "/orders", buyer, Map.of("merchantId", merchantId, "couponId", coupon),
                UUID.randomUUID().toString()).path("id").asLong();
        long user = jdbc.queryForObject("SELECT user_id FROM orders WHERE id=?", Long.class, id);
        String path = "/catalog/" + merchantId + "/ranking/today";
        ok("GET", path, null, null); // 先缓存旧榜，支付后必须能看到新销量
        ok("POST", "/orders/" + id + "/pay", buyer, null);
        ok("POST", "/orders/" + id + "/pay/callback", buyer, null);
        await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> {
            assertThat(ok("GET", "/me/points", buyer, null).path("balance").asLong()).isEqualTo(25);
            assertThat(ok("GET", path, null, null).valueStream()
                    .filter(row -> row.path("product").path("id").asLong() == dish)
                    .map(row -> row.path("quantity").asInt())).containsExactly(2);
            assertThat(ok("GET", "/admin/stats/today", admin, null).path("paidOrders").asLong()).isPositive();
        });
        assertThat(ok("GET", "/me/points?userId=" + user, stranger, null).path("entries").isEmpty()).isTrue();
        assertThat(call("GET", "/me/points", admin, null, null).status()).isEqualTo(403);
        assertThat(call("GET", "/me/points", null, null, null).status()).isEqualTo(401);
        assertThat(call("GET", "/admin/stats/today", buyer, null, null).status()).isEqualTo(403);
        assertThat(ok("GET", "/admin/stats/today?merchantId=" + merchantId, otherAdmin, null)
                .path("paidOrders").asLong()).isZero();

        String payload = jdbc.queryForObject("""
                SELECT payload FROM message_outbox WHERE event_type='NEW_ORDER' AND business_id=?
                """, String.class, id);
        Events event = json.readValue(payload, Events.class);
        // 模拟 Broker 已接收，但进程没有写回 SENT 的持久化现场，让真实中继重发同一事件。
        await().atMost(Duration.ofSeconds(5)).until(() -> "SENT".equals(jdbc.queryForObject(
                "SELECT status FROM message_outbox WHERE id=?", String.class, event.id())));
        var originalAttempts = jdbc.queryForObject("SELECT attempts FROM message_outbox WHERE id=?", Integer.class,
                event.id());
        double beforePoints = processed(POINTS_GROUP);
        double beforeSales = processed(SALES_GROUP);
        assertThat(jdbc.update("""
                UPDATE message_outbox SET status='SENDING', lease_token=UUID(),
                    next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=? AND status='SENT'
                """, event.id())).isOne();
        await().atMost(Duration.ofSeconds(15)).until(() -> processed(POINTS_GROUP) > beforePoints
                && processed(SALES_GROUP) > beforeSales && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT status='SENT' AND attempts > ? AND lease_token IS NULL
                FROM message_outbox WHERE id=?
                """, Boolean.class, originalAttempts, event.id())));
        assertThat(jdbc.queryForObject("SELECT payload FROM message_outbox WHERE id=?", String.class, event.id()))
                .isEqualTo(payload);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM points_ledger WHERE order_id=?", Integer.class, id))
                .isOne();
        assertThat(jdbc.queryForObject("""
                SELECT SUM(quantity) FROM merchant_daily_item_sales
                WHERE merchant_id=? AND item_type='DISH' AND item_id=?
                """, Long.class, merchantId, dish)).isEqualTo(2L);

        // 同一任务两组独立归档，重复归档不应覆盖或增加记录。
        for (String group : List.of(POINTS_GROUP, SALES_GROUP, POINTS_GROUP)) {
            outbox.recordDead(event.id(), event, 5, group, "集成测试归档");
        }
        var failures = ok("GET", "/admin/outbox?status=DEAD", admin, null).valueStream()
                .filter(row -> row.path("businessId").asLong() == id).toList();
        assertThat(failures).extracting(row -> row.path("consumerGroup").asText())
                .containsExactlyInAnyOrder(POINTS_GROUP, SALES_GROUP);
        String failed = failures.stream().filter(row -> row.path("consumerGroup").asText().equals(POINTS_GROUP))
                .findFirst().orElseThrow().path("id").asText();
        assertThat(call("POST", "/admin/outbox/" + failed + "/retry", otherAdmin, null, null).status()).isEqualTo(404);
        double before = processed(POINTS_GROUP);
        ok("POST", "/admin/outbox/" + failed + "/retry", admin, null);
        await().atMost(Duration.ofSeconds(15)).until(() -> processed(POINTS_GROUP) > before);
        assertThat(jdbc.queryForObject("""
                SELECT target_group FROM message_outbox WHERE business_id=? AND target_group IS NOT NULL
                """, String.class, id)).isEqualTo(POINTS_GROUP);
        assertThat(jdbc.queryForObject("""
                SELECT consumer_group FROM message_dead_letter WHERE business_id=? AND replayed_at IS NULL
                """, String.class, id)).isEqualTo(SALES_GROUP);
        assertThat(ok("GET", "/me/points", buyer, null).path("entries").size()).isOne();

        assertThat(ok("GET", PENDING_SUMMARY, admin, null).get("pendingCount").asLong()).isOne();
        transition(id, "REJECT");
        assertThat(ok("GET", PENDING_SUMMARY, admin, null).get("pendingCount").asLong()).isZero();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            var wallet = ok("GET", "/me/points", buyer, null);
            assertThat(wallet.path("balance").asLong()).isZero();
            assertThat(wallet.path("entries").size()).isEqualTo(2);
            assertThat(ok("GET", path, null, null).valueStream()
                    .noneMatch(row -> row.path("product").path("id").asLong() == dish)).isTrue();
            assertThat(jdbc.queryForObject("SELECT status FROM sales_order_record WHERE order_id=?",
                    String.class, id)).isEqualTo("REFUNDED");
        });
        // 支付事件换 ID、在退款后晚到，两个业务组都必须保持退款终态。
        double pointCount = processed(POINTS_GROUP);
        double salesCount = processed(SALES_GROUP);
        String lateId = UUID.randomUUID().toString();
        publisher.publish(lateId, new Events(lateId, EventType.NEW_ORDER, id, merchantId, user, "PAID", Instant.now()));
        await().atMost(Duration.ofSeconds(15)).until(() ->
                processed(POINTS_GROUP) > pointCount && processed(SALES_GROUP) > salesCount);
        assertThat(ok("GET", "/me/points", buyer, null).path("balance").asLong()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM sales_order_record WHERE order_id=?", String.class, id))
                .isEqualTo("REFUNDED");
    }

    private double processed(String group) {
        return metrics.counter("campusfood.rocket.consume", "group", group, "result", "processed").count();
    }

    @Test
    void pendingSummaryCountsAllButOnlyListsTheOldestTwentyForCurrentMerchant() {
        String manager = loginOtherMerchant();
        long shop = ok("GET", "/auth/me", manager, null).get("merchantId").asLong();
        String buyer = register();
        long user = ok("GET", "/auth/me", buyer, null).get("id").asLong();
        assertThat(call("GET", PENDING_SUMMARY, null, null, null).status()).isEqualTo(401);
        assertThat(call("GET", PENDING_SUMMARY, buyer, null, null).status()).isEqualTo(403);
        var empty = ok("GET", PENDING_SUMMARY, manager, null);
        assertThat(empty.get("pendingCount").asLong()).isZero();
        assertThat(empty.get("overdueCount").asLong()).isZero();
        assertThat(empty.get("oldestWaitingSeconds").asLong()).isZero();
        assertThat(empty.get("overdueOrderIds").isArray()).isTrue();
        assertThat(empty.get("overdueOrderIds").isEmpty()).isTrue();
        assertThat(empty.get("overdueAfterSeconds").asInt()).isEqualTo(60);
        assertThat(empty.get("reminderIntervalSeconds").asInt()).isEqualTo(60);
        assertThat(empty.get("pollIntervalSeconds").asInt()).isEqualTo(10);

        // 同一支付时间按 ID 排序。最老单故意后插入，另有一笔刚付和多笔已处理的订单。
        var now = jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class);
        var rows = new ArrayList<Object[]>();
        for (int i = 0; i < 20; i++) {
            rows.add(new Object[]{user, shop, "tie_" + i, "PAID", now.minusSeconds(60)});
        }
        rows.add(new Object[]{user, shop, "oldest", "PAID", now.minusSeconds(120)});
        rows.add(new Object[]{user, shop, "recent", "PAID", now});
        for (String status : List.of("PREPARING", "READY", "COMPLETED", "CANCELLED")) {
            rows.add(new Object[]{user, shop, status, status, now.minusSeconds(300)});
        }
        jdbc.batchUpdate("""
                INSERT INTO orders (user_id, merchant_id, request_key, status, paid_at, subtotal, discount, total,
                                    remark, created_at, expire_at, updated_at)
                VALUES (?,?,?,?,?,10,0,10,'',UTC_TIMESTAMP(6)-INTERVAL 6 MINUTE,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, rows);

        var result = ok("GET", PENDING_SUMMARY + "?merchantId=" + merchantId, manager, null);
        assertThat(result.get("pendingCount").asLong()).isEqualTo(22);
        assertThat(result.get("overdueCount").asLong()).isEqualTo(21);
        assertThat(result.get("oldestWaitingSeconds").asLong()).isBetween(120L, 179L);
        var expected = jdbc.queryForList("SELECT id FROM orders WHERE merchant_id=? AND request_key LIKE 'tie%' ORDER BY id LIMIT 19",
                Long.class, shop);
        expected.addFirst(jdbc.queryForObject("SELECT id FROM orders WHERE merchant_id=? AND request_key='oldest'", Long.class, shop));
        assertThat(result.get("overdueOrderIds").valueStream().map(JsonNode::asLong)).containsExactlyElementsOf(expected);
        assertThat(ok("GET", PENDING_SUMMARY + "?merchantId=" + shop, admin, null)).isEqualTo(empty);
    }

    @Test
    void employeePermissionsAndSessionRevocationFollowCurrentDatabaseRole() {
        String username = "staff_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long employeeId = ok("POST", "/admin/employees", admin, Map.of("username", username,
                "password", USER_PASSWORD, "displayName", "测试员工", "role", "STAFF")).path("id").asLong();

        String employeeToken = ok("POST", "/auth/login", null, Map.of("username", username,
                "password", USER_PASSWORD, "portal", "ADMIN")).path("accessToken").asText();
        assertThat(ok("GET", "/auth/me", employeeToken, null).path("role").asText()).isEqualTo("STAFF");
        ok("GET", "/admin/orders", employeeToken, null);
        ok("GET", PENDING_SUMMARY, employeeToken, null);
        long dish = createDish(100);
        String productPath = "/admin/products/DISH/" + dish;
        String ledgerPath = productPath + "/stock-movements";
        ok("PATCH", productPath + "/stock", admin, Map.of("delta", -3));
        var latest = ok("GET", ledgerPath + "?limit=1", employeeToken, null);
        assertThat(latest.size()).isEqualTo(1);
        var adjusted = latest.get(0);
        assertThat(adjusted.path("reason").asText()).isEqualTo("MANUAL_ADJUSTMENT");
        assertThat(adjusted.path("actorId").asLong()).isEqualTo(adminId);
        assertThat(adjusted.path("delta").asInt()).isEqualTo(-3);
        assertThat(adjusted.path("stockAfter").asInt()).isEqualTo(97);
        var previous = ok("GET", ledgerPath + "?limit=1&beforeId=" + adjusted.path("id").asLong(), employeeToken, null);
        assertThat(previous.size()).isEqualTo(1);
        assertThat(previous.get(0).path("reason").asText()).isEqualTo("PRODUCT_CREATED");
        assertThat(previous.get(0).path("stockAfter").asInt()).isEqualTo(100);
        assertThat(call("PATCH", productPath + "/stock", employeeToken, Map.of("delta", 1), null).status()).isEqualTo(403);
        assertThat(call("GET", ledgerPath, register(), null, null).status()).isEqualTo(403);
        assertThat(call("GET", ledgerPath + "?merchantId=" + merchantId, loginOtherMerchant(), null, null).status())
                .isEqualTo(404);
        assertThat(call("POST", "/admin/categories", employeeToken, Map.of("name", "无管理权限", "sort", 1), null)
                .status()).isEqualTo(403);
        ok("PUT", "/admin/employees/" + employeeId, admin, Map.of(
                "displayName", "停用员工", "role", "STAFF", "enabled", false));
        assertThat(call("GET", "/auth/me", employeeToken, null, null).status()).isEqualTo(401);
        assertThat(call("POST", "/auth/login", null, Map.of("username", username,
                "password", USER_PASSWORD, "portal", "ADMIN"), null).status()).isEqualTo(401);
    }

    @Test
    void earlyAndDuplicateExpiryDeliveriesRestoreStockOnlyOnce() {
        String customer = register();
        long dish = createDish(3);
        addToCart(customer, dish);
        long id = order(customer, UUID.randomUUID().toString()).path("id").asLong();
        assertThat(stock(dish)).isEqualTo(2);
        Events duplicate = new Events(UUID.randomUUID().toString(), EventType.ORDER_TIMEOUT, id,
                merchantId, null, null, Instant.now().minusSeconds(2));
        publisher.publish(duplicate.id(), duplicate);
        assertThat(ok("GET", "/orders/" + id, customer, null).path("status").asText()).isEqualTo("PENDING_PAYMENT");

        await().atMost(Duration.ofSeconds(18)).untilAsserted(() ->
                assertThat(ok("GET", "/orders/" + id, customer, null).path("status").asText()).isEqualTo("CANCELLED"));
        publisher.publish(duplicate.id(), duplicate);
        ok("POST", "/orders/" + id + "/cancel", customer, null);
        assertThat(stock(dish)).isEqualTo(3);
        assertThat(ok("GET", "/me/points", customer, null).path("entries").isEmpty()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sales_order_record WHERE order_id=?", Integer.class, id))
                .isZero();
        assertThat(call("POST", "/orders/" + id + "/pay", customer, null, null).status()).isEqualTo(409);
    }

    @Test
    void brokerOutagePreservesDeadlineAndCouponsAreImmediatelyUsable() {
        String owner = register();
        long activity = publishActivity(1);
        long dish = createDish(2);
        addToCart(owner, dish);
        var docker = ROCKET.getDockerClient();
        docker.pauseContainerCmd(ROCKET.getContainerId()).exec();
        long id;
        try {
            String path = "/coupons/activities/" + activity + "/claim";
            JsonNode coupon = ok("POST", path, owner, null);
            assertThat(coupon.path("status").asText()).isEqualTo("AVAILABLE");
            assertThat(ok("POST", path, owner, null).path("id")).isEqualTo(coupon.path("id"));
            JsonNode created = ok("POST", "/orders", owner, Map.of("merchantId", merchantId,
                    "couponId", coupon.path("id").asLong()), UUID.randomUUID().toString());
            id = created.path("id").asLong();
            assertThat(created.path("discount").decimalValue()).isEqualByComparingTo("2.00");
            String recordedDeadline = jdbc.queryForObject("""
                    SELECT JSON_UNQUOTE(JSON_EXTRACT(payload, '$.executeAt')) FROM message_outbox
                    WHERE business_id = ? AND event_type = 'ORDER_TIMEOUT'
                    """, String.class, id);
            assertThat(Instant.parse(recordedDeadline)).isEqualTo(Instant.parse(created.path("expireAt").asText()));
            await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.queryForObject("""
                    SELECT expire_at <= UTC_TIMESTAMP(6) FROM orders WHERE id = ?
                    """, Boolean.class, id));
            assertThat(jdbc.queryForObject("""
                    SELECT status FROM message_outbox WHERE business_id = ? AND event_type = 'ORDER_TIMEOUT'
                    """, String.class, id)).isIn("SENDING", "PENDING");
        } finally {
            docker.unpauseContainerCmd(ROCKET.getContainerId()).exec();
        }
        await().atMost(Duration.ofSeconds(45)).untilAsserted(() -> {
            assertThat(jdbc.queryForObject("""
                    SELECT status FROM message_outbox WHERE business_id = ? AND event_type = 'ORDER_TIMEOUT'
                    """, String.class, id)).isEqualTo("SENT");
            assertThat(stock(dish)).isEqualTo(2);
            assertThat(ok("GET", "/orders/" + id, owner, null).path("status").asText()).isEqualTo("CANCELLED");
            assertThat(ok("GET", "/coupons/mine", owner, null).get(0).path("status").asText()).isEqualTo("AVAILABLE");
        });
    }

    @Test
    void onlyOwningMerchantCanReplayAnArchivedOrderEvent() {
        String owner = register();
        String failureId = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO message_dead_letter (id, event_id, business_id, merchant_id, event_type, payload, attempts, last_error)
                VALUES (?, ?, 1, ?, 'ORDER_TIMEOUT', JSON_OBJECT('id', ?, 'businessId', 1, 'merchantId', ?,
                      'type', 'ORDER_TIMEOUT', 'executeAt', '2020-01-01T00:00:00Z'), 3, 'integration fixture')
                """, failureId, eventId, merchantId, eventId, merchantId);
        String otherAdmin = loginOtherMerchant();
        assertThat(ok("GET", "/admin/outbox?status=DEAD", otherAdmin, null).isEmpty()).isTrue();
        assertThat(call("POST", "/admin/outbox/" + failureId + "/retry", otherAdmin, null, null).status()).isEqualTo(404);
        assertThat(call("POST", "/admin/outbox/" + failureId + "/retry", owner, null, null).status()).isEqualTo(403);
        assertThat(ok("GET", "/admin/outbox?status=DEAD", admin, null).valueStream().map(row -> row.path("id").asText()))
                .contains(failureId);

        ok("POST", "/admin/outbox/" + failureId + "/retry", admin, null);
        assertThat(call("POST", "/admin/outbox/" + failureId + "/retry", admin, null, null).status()).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM message_dead_letter WHERE id = ? AND replay_outbox_id IS NOT NULL",
                Integer.class, failureId)).isEqualTo(1);
    }

    @Test
    void hotCatalogRefillAndRedisFailureRecoverCommittedInvalidation() throws Exception {
        long dish = createDish(10);
        await().atMost(Duration.ofSeconds(5)).until(() ->
                jdbc.queryForObject("SELECT count(*) FROM catalog_invalidation WHERE merchant_id = ?", Integer.class, merchantId) == 0);
        ok("GET", detailPath(dish), null, null);
        String generation = redis.opsForValue().get(RedisKeys.catalogGeneration(merchantId));
        redis.delete(RedisKeys.catalogEntry(merchantId, generation, "detail:DISH:" + dish));
        double loadsBefore = metrics.counter("campusfood.catalog.cache.load").count();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JsonNode>> requests = new ArrayList<>();
            for (int index = 0; index < 12; index++) {
                requests.add(workers.submit(() -> ok("GET", detailPath(dish), null, null)));
            }
            for (Future<JsonNode> request : requests) {
                assertThat(request.get(10, TimeUnit.SECONDS).path("id").asLong()).isEqualTo(dish);
            }
        }
        assertThat(metrics.counter("campusfood.catalog.cache.load").count() - loadsBefore).isBetween(1.0, 2.0);

        long category = ok("GET", "/admin/categories", admin, null).get(0).path("id").asLong();
        var redisClient = REDIS.getDockerClient();
        redisClient.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            catalog.updateProduct(merchantId, adminId, ProductType.DISH, dish, new ProductInput(ProductType.DISH, category,
                    "故障期间提交", "", "", new BigDecimal("19.00"), null, true, List.of(), null));
            assertThat(ok("GET", detailPath(dish), null, null).path("name").asText()).isEqualTo("故障期间提交");
            assertThat(call("GET", "/auth/me", admin, null, null).status()).isEqualTo(503);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog_invalidation WHERE merchant_id = ?",
                    Integer.class, merchantId)).isEqualTo(1);
        } finally {
            redisClient.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.queryForObject("SELECT count(*) FROM catalog_invalidation WHERE merchant_id = ?", Integer.class, merchantId) == 0);
        assertThat(ok("GET", detailPath(dish), null, null).path("price").decimalValue()).isEqualByComparingTo("19.00");
    }

    @Test
    void oldRefillCannotReplaceNewGenerationAndLiveStateOverridesWarmCache() throws Exception {
        long dish = createDish(3);
        String detail = detailPath(dish);
        long category = ok("GET", "/admin/categories", admin, null).get(0).path("id").asLong();
        ok("GET", detail, null, null);
        await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM catalog_invalidation WHERE merchant_id = ?", Integer.class, merchantId) == 0);
        var loaded = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        String key = "slow-price:" + dish;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> slow = pool.submit(() -> cache.value(merchantId, key, String.class, () -> {
                String price = jdbc.queryForObject("SELECT price FROM dish WHERE id = ?", String.class, dish);
                loaded.countDown();
                try {
                    if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("Timed out waiting for update");
                } catch (InterruptedException interrupted) {
                    throw new IllegalStateException(interrupted);
                }
                return price;
            }));
            try {
                assertThat(loaded.await(5, TimeUnit.SECONDS)).isTrue();
                ok("PUT", "/admin/products/DISH/" + dish, admin, Map.of("type", "DISH", "categoryId", category,
                        "name", "新价格", "price", "17.80", "available", true));
                await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                        "SELECT COUNT(*) FROM catalog_invalidation WHERE merchant_id = ?", Integer.class, merchantId) == 0);
            } finally {
                resume.countDown();
            }
            assertThat(slow.get()).isEqualTo("13.50");
        }
        assertThat(cache.value(merchantId, key, String.class, () -> "17.80")).isEqualTo("17.80");
        assertThat(ok("GET", detail, null, null).path("price").decimalValue()).isEqualByComparingTo("17.80");
        jdbc.update("UPDATE merchant SET enabled = FALSE WHERE id = ?", merchantId);
        try {
            assertThat(call("GET", detail, null, null, null).body().path("code").asText()).isEqualTo("MERCHANT_NOT_FOUND");
        } finally {
            jdbc.update("UPDATE merchant SET enabled = TRUE WHERE id = ?", merchantId);
        }
        jdbc.update("UPDATE dish SET available = FALSE WHERE id = ?", dish);
        assertThat(call("GET", detail, null, null, null).body().path("code").asText()).isEqualTo("PRODUCT_NOT_FOUND");
    }

    private String register() {
        return ok("POST", "/auth/register", null, Map.of("username", "it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                "password", USER_PASSWORD, "displayName", "集成测试")).path("accessToken").asText();
    }

    private long publishActivity(int stock) {
        Instant start = Instant.now().minusSeconds(2);
        return ok("POST", "/admin/coupons/activities", admin, Map.of("title", "隔离测试活动", "totalStock", stock,
                "amount", 2.00, "threshold", 10.00, "startAt", start.toString(),
                "endAt", start.plusSeconds(180).toString(), "validUntil", start.plusSeconds(360).toString())).path("id").asLong();
    }

    private String loginOtherMerchant() {
        String foreignMerchant = "测试商家-" + UUID.randomUUID();
        String foreignAccount = "foreign_" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO merchant (name) VALUES (?)", foreignMerchant);
        jdbc.update("""
                INSERT INTO employee (merchant_id, username, password_hash, display_name, role)
                SELECT m.id, ?, e.password_hash, '隔离管理员', 'ADMIN'
                FROM merchant m JOIN employee e ON e.username = 'admin'
                WHERE m.name = ?
                """, foreignAccount, foreignMerchant);
        return ok("POST", "/auth/login", null,
                Map.of("username", foreignAccount, "password", DEMO_PASSWORD, "portal", "ADMIN")).path("accessToken").asText();
    }

    private long createDish(int stock) {
        long category = ok("GET", "/admin/categories", admin, null).get(0).path("id").asLong();
        return ok("POST", "/admin/products", admin, Map.of("type", "DISH", "categoryId", category,
                "name", "测试菜品", "price", "13.50", "stock", stock, "available", true, "items", List.of())).path("id").asLong();
    }

    private int stock(long id) {
        return jdbc.queryForObject("SELECT stock FROM dish WHERE id = ?", Integer.class, id);
    }

    private String detailPath(long dish) {
        return "/catalog/" + merchantId + "/products/DISH/" + dish;
    }

    private void addToCart(String user, long dish) {
        ok("PUT", "/cart/items", user, Map.of("merchantId", merchantId, "type", "DISH", "productId", dish, "quantity", 1));
    }

    private JsonNode order(String user, String idempotencyKey) {
        return ok("POST", "/orders", user, Map.of("merchantId", merchantId), idempotencyKey);
    }

    private void transition(long orderId, String action) {
        ok("POST", "/admin/orders/" + orderId + "/transition", admin, Map.of("action", action));
    }

    private JsonNode ok(String method, String path, String access, Object body) {
        return ok(method, path, access, body, null);
    }

    private JsonNode ok(String method, String path, String access, Object body, String key) {
        Reply response = call(method, path, access, body, key);
        assertThat(response.status()).as("%s %s response %s", method, path, response.body().path("code")).isBetween(200, 299);
        assertThat(response.body().path("code").asText()).isEqualTo("OK");
        return response.body().path("data");
    }

    private Reply call(String method, String path, String access, Object body, String key) {
        try {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path))
                    .timeout(Duration.ofSeconds(12));
            if (access != null) {
                request.header("Authorization", "Bearer " + access);
            }
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            if (body != null) {
                request.header("Content-Type", "application/json");
            }
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), json.readTree(response.body()));
        } catch (Exception exception) {
            throw new IllegalStateException("HTTP test request failed: " + method + " " + path, exception);
        }
    }

    private ReceivedSocket socket(String token) {
        String ticket = ok("POST", "/auth/ws-ticket", token, null).path("ticket").asText();
        Inbox inbox = new Inbox();
        WebSocket socket = http.newWebSocketBuilder().buildAsync(
                URI.create("ws://127.0.0.1:" + port + "/ws/orders?ticket=" + ticket), inbox).join();
        return new ReceivedSocket(socket, inbox);
    }

    private record Reply(int status, JsonNode body) {
    }

    private final class ReceivedSocket {
        private final WebSocket socket;
        private final Inbox inbox;

        private ReceivedSocket(WebSocket socket, Inbox inbox) {
            this.socket = socket;
            this.inbox = inbox;
        }

        private void expect(String type, long orderId) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (System.nanoTime() < deadline) {
                String text = inbox.messages.poll(200, TimeUnit.MILLISECONDS);
                if (text != null && text.startsWith("{")) {
                    JsonNode event = json.readTree(text);
                    if (event.path("orderId").asLong() == orderId && event.path("type").asText().equals(type)) {
                        return;
                    }
                }
            }
            throw new AssertionError("Missing socket event " + type + " for order " + orderId);
        }
    }

    private static final class Inbox implements WebSocket.Listener {
        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder frame = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            frame.append(data);
            if (last) {
                messages.add(frame.toString());
                frame.setLength(0);
            }
            socket.request(1);
            return null;
        }
    }
}
