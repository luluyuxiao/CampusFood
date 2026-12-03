package com.campusfood;

import com.campusfood.catalog.CatalogModels.ProductInput;
import com.campusfood.catalog.CatalogModels.ProductType;
import com.campusfood.catalog.CatalogService;
import com.campusfood.common.RedisKeys;
import com.campusfood.messaging.ConfirmedPublisher;
import com.campusfood.messaging.EventType;
import com.campusfood.messaging.Events;
import com.campusfood.messaging.RabbitRoutes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "campusfood.demo.enabled=true",
        "campusfood.order.payment-window-seconds=10",
        "campusfood.order.expiry-scan-ms=300000",
        "campusfood.coupon.reclaim-ms=1500",
        "campusfood.messaging.outbox-delay-ms=200",
        "campusfood.coupon.relay-delay-ms=200",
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
    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4.4.1-management-alpine")
            .withAdminUser("integration").withAdminPassword(UUID.randomUUID().toString());
    static final String DEMO_PASSWORD = UUID.randomUUID().toString();
    static final String USER_PASSWORD = UUID.randomUUID().toString();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        registry.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        registry.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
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
    ConfirmedPublisher publisher;
    @Autowired
    AmqpAdmin rabbitAdmin;
    @Autowired
    CatalogService catalog;
    @Autowired
    MeterRegistry metrics;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private String admin;
    private long merchantId;

    @BeforeEach
    void signIn() {
        admin = ok("POST", "/auth/login", null,
                Map.of("username", "admin", "password", DEMO_PASSWORD, "portal", "ADMIN")).path("accessToken").asText();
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

            assertThat(ok("POST", "/orders/" + id + "/pay", customer, null).path("status").asText()).isEqualTo("PAID");
            assertThat(ok("POST", "/orders/" + id + "/pay/callback", customer, null).path("status").asText()).isEqualTo("PAID");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_record WHERE order_id = ?", Integer.class, id)).isEqualTo(1);
            merchantSocket.expect("NEW_ORDER", id);

            ok("POST", "/orders/" + id + "/urge", customer, null);
            merchantSocket.expect("ORDER_URGED", id);
            transition(id, "ACCEPT");
            userSocket.expect("ORDER_UPDATED", id);
            userSocket.socket.sendClose(WebSocket.NORMAL_CLOSURE, "reload").join();
            transition(id, "READY");
            var reconnected = socket(customer);
            try {
                assertThat(ok("GET", "/orders/" + id, customer, null).path("status").asText()).isEqualTo("READY");
                transition(id, "COMPLETE");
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
    void employeePermissionsAndSessionRevocationFollowCurrentDatabaseRole() {
        String username = "staff_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long employeeId = ok("POST", "/admin/employees", admin, Map.of("username", username,
                "password", USER_PASSWORD, "displayName", "测试员工", "role", "STAFF")).path("id").asLong();

        String employeeToken = ok("POST", "/auth/login", null, Map.of("username", username,
                "password", USER_PASSWORD, "portal", "ADMIN")).path("accessToken").asText();
        assertThat(ok("GET", "/auth/me", employeeToken, null).path("role").asText()).isEqualTo("STAFF");
        ok("GET", "/admin/orders", employeeToken, null);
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
        publisher.publish(duplicate);
        assertThat(ok("GET", "/orders/" + id, customer, null).path("status").asText()).isEqualTo("PENDING_PAYMENT");

        await().atMost(Duration.ofSeconds(18)).untilAsserted(() ->
                assertThat(ok("GET", "/orders/" + id, customer, null).path("status").asText()).isEqualTo("CANCELLED"));
        publisher.publish(duplicate);
        ok("POST", "/orders/" + id + "/cancel", customer, null);
        assertThat(stock(dish)).isEqualTo(3);
        assertThat(call("POST", "/orders/" + id + "/pay", customer, null, null).status()).isEqualTo(409);
    }

    @Test
    void reservingWhileBrokerIsStoppedRecoversWithStableRequest() throws Exception {
        String owner = register();
        String stranger = register();
        long activity = publishActivity(1);
        assertThat(RABBIT.execInContainer("rabbitmqctl", "stop_app").getExitCode()).isZero();
        String request;
        try {
            JsonNode claim = ok("POST", "/coupons/activities/" + activity + "/claim", owner, null);
            request = claim.path("requestId").asText();
            assertThat(claim.path("status").asText()).isEqualTo("PENDING");
            assertThat(ok("POST", "/coupons/activities/" + activity + "/claim", owner, null).path("requestId").asText()).isEqualTo(request);
            assertThat(call("GET", "/coupons/claims/" + request, stranger, null, null).status()).isEqualTo(404);
            assertThat(call("POST", "/coupons/activities/" + activity + "/claim", stranger, null, null).status()).isEqualTo(409);
            assertThat(jdbc.queryForObject("SELECT stock FROM coupon_activity WHERE id = ?", Integer.class, activity)).isEqualTo(1);
        } finally {
            assertThat(RABBIT.execInContainer("rabbitmqctl", "start_app").getExitCode()).isZero();
        }
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(ok("GET", "/coupons/claims/" + request, owner, null).path("status").asText()).isEqualTo("SUCCEEDED"));
        long userId = ok("GET", "/auth/me", owner, null).path("id").asLong();
        publisher.publish(new Events(request, EventType.COUPON_CLAIM, activity, merchantId, userId, null, Instant.now()));
        assertThat(jdbc.queryForObject("SELECT stock FROM coupon_activity WHERE id = ?", Integer.class, activity)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_coupon WHERE activity_id = ?", Integer.class, activity)).isEqualTo(1);

        long dish = createDish(2);
        long coupon = ok("GET", "/coupons/mine?merchantId=" + merchantId, owner, null).get(0).path("id").asLong();
        addToCart(owner, dish);
        JsonNode created = ok("POST", "/orders", owner, Map.of("merchantId", merchantId, "couponId", coupon),
                UUID.randomUUID().toString());
        assertThat(created.path("discount").decimalValue()).isEqualByComparingTo("2.00");
        ok("POST", "/orders/" + created.path("id").asLong() + "/pay", owner, null);
        assertThat(ok("GET", "/coupons/mine?merchantId=" + merchantId, owner, null).get(0).path("status").asText()).isEqualTo("USED");
    }

    @Test
    void mandatoryReturnCountsAsPublishFailure() {
        Binding binding = new Binding(RabbitRoutes.CLAIM_QUEUE, Binding.DestinationType.QUEUE,
                RabbitRoutes.EVENTS, RabbitRoutes.CLAIM, Map.of());
        rabbitAdmin.removeBinding(binding);
        try {
            var event = new Events(UUID.randomUUID().toString(), EventType.COUPON_CLAIM, 99, merchantId, 99L, null, Instant.now());
            assertThatThrownBy(() -> publisher.publish(event)).hasMessageContaining("NO_ROUTE");
        } finally {
            rabbitAdmin.declareBinding(binding);
        }
    }

    @Test
    void deadCouponDeliveryIsArchivedAndOnlyItsMerchantCanReplayIt() {
        String owner = register();
        String stranger = register();
        long strangerId = ok("GET", "/auth/me", stranger, null).path("id").asLong();
        long activity = publishActivity(1);
        Binding binding = new Binding(RabbitRoutes.CLAIM_QUEUE, Binding.DestinationType.QUEUE,
                RabbitRoutes.EVENTS, RabbitRoutes.CLAIM, Map.of());
        rabbitAdmin.removeBinding(binding);
        String request;
        try {
            request = ok("POST", "/coupons/activities/" + activity + "/claim", owner, null).path("requestId").asText();
            // Simulate an inconsistent durable request row so every consumer attempt rolls back.
            jdbc.update("""
                    INSERT INTO coupon_claim_request (request_id, activity_id, user_id, status, accepted_at)
                    VALUES (?, ?, ?, 'PENDING', UTC_TIMESTAMP(6))
                    """, request, activity, strangerId);
        } finally {
            rabbitAdmin.declareBinding(binding);
        }
        await().atMost(Duration.ofSeconds(25)).untilAsserted(() ->
                assertThat(jdbc.queryForList("SELECT id FROM message_dead_letter WHERE event_id = ?", String.class,
                        request)).hasSize(1));
        String failureId = jdbc.queryForObject("SELECT id FROM message_dead_letter WHERE event_id = ?", String.class, request);
        assertThat(ok("GET", "/coupons/claims/" + request, owner, null).path("status").asText()).isEqualTo("PENDING");
        assertThat(call("POST", "/coupons/activities/" + activity + "/claim", stranger, null, null).status()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT stock FROM coupon_activity WHERE id = ?", Integer.class, activity)).isEqualTo(1);

        String foreignMerchant = "测试商家-" + UUID.randomUUID();
        String foreignAccount = "foreign_" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO merchant (name) VALUES (?)", foreignMerchant);
        jdbc.update("""
                INSERT INTO employee (merchant_id, username, password_hash, display_name, role)
                SELECT m.id, ?, e.password_hash, '隔离管理员', 'ADMIN'
                FROM merchant m JOIN employee e ON e.username = 'admin'
                WHERE m.name = ?
                """, foreignAccount, foreignMerchant);
        String otherAdmin = ok("POST", "/auth/login", null,
                Map.of("username", foreignAccount, "password", DEMO_PASSWORD, "portal", "ADMIN")).path("accessToken").asText();
        assertThat(ok("GET", "/admin/outbox?status=DEAD", otherAdmin, null).isEmpty()).isTrue();
        assertThat(call("POST", "/admin/outbox/" + failureId + "/retry", otherAdmin, null, null).status()).isEqualTo(404);
        assertThat(call("POST", "/admin/outbox/" + failureId + "/retry", owner, null, null).status()).isEqualTo(403);
        assertThat(ok("GET", "/admin/outbox?status=DEAD", admin, null).valueStream().map(row -> row.path("id").asText()))
                .contains(failureId);

        jdbc.update("DELETE FROM coupon_claim_request WHERE request_id = ? AND user_id = ?", request, strangerId);
        ok("POST", "/admin/outbox/" + failureId + "/retry", admin, null);
        assertThat(call("POST", "/admin/outbox/" + failureId + "/retry", admin, null, null).status()).isEqualTo(404);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(ok("GET", "/coupons/claims/" + request, owner, null).path("status").asText()).isEqualTo("SUCCEEDED"));
        assertThat(jdbc.queryForObject("SELECT stock FROM coupon_activity WHERE id = ?", Integer.class, activity)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_coupon WHERE activity_id = ?", Integer.class, activity))
                .isEqualTo(1);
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
            catalog.updateProduct(merchantId, ProductType.DISH, dish, new ProductInput(ProductType.DISH, category,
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
