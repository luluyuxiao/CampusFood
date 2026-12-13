package com.campusfood.websocket;

import com.campusfood.auth.model.Principal;
import com.campusfood.auth.model.Role;
import com.campusfood.auth.service.AuthService;
import com.campusfood.common.DomainException;
import com.campusfood.common.RedisKeys;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@Component
public class OrderSocket extends TextWebSocketHandler {
    static final String PRINCIPAL = "campusfood.principal";
    private static final String CONNECTION = "campusfood.socket";
    private static final Logger log = LoggerFactory.getLogger(OrderSocket.class);
    private static final int CONNECTION_LIMIT_PER_AUDIENCE = 64;

    private final AuthService auth;
    private final ObjectMapper json;
    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final Map<Audience, Map<String, Connection>> connections = new ConcurrentHashMap<>();

    public OrderSocket(AuthService auth, ObjectMapper json, StringRedisTemplate redis, MeterRegistry metrics, Clock clock) {
        this.auth = auth;
        this.json = json;
        this.redis = redis;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        Principal principal = (Principal) session.getAttributes().get(PRINCIPAL);
        if (principal == null) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        session.setTextMessageSizeLimit(256);
        Audience audience = Audience.forPrincipal(principal);
        var connection = new Connection(audience, principal.sessionId(),
                new ConcurrentWebSocketSessionDecorator(session, 3500, 16_384), clock.instant());
        connections.compute(audience, (ignored, existing) -> {
            Map<String, Connection> bucket = existing == null ? new ConcurrentHashMap<>() : existing;
            if (bucket.size() < CONNECTION_LIMIT_PER_AUDIENCE) {
                bucket.put(session.getId(), connection);
                session.getAttributes().put(CONNECTION, connection);
            }
            return bucket;
        });
        if (!session.getAttributes().containsKey(CONNECTION)) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Connection limit"));
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        var connection = (Connection) session.getAttributes().get(CONNECTION);
        if (connection == null) {
            return;
        }
        if (!"ping".equals(message.getPayload())) {
            close(connection, CloseStatus.POLICY_VIOLATION);
            return;
        }
        if (authorized(connection)) {
            connection.lastSeen = clock.instant();
            send(connection, new TextMessage("pong"));
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        var connection = (Connection) session.getAttributes().get(CONNECTION);
        if (connection != null) {
            close(connection, CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        var connection = (Connection) session.getAttributes().get(CONNECTION);
        if (connection != null) {
            remove(connection);
        }
    }

    public void notify(String eventId, String type, long orderId, long merchantId, long userId, String status) {
        // 全应用实例通过 Redis 订阅同一事件。业务事务已提交，客户端可随时通过 REST 补拉。
        Event event = new Event(eventId, type, orderId, merchantId, userId, status);
        try {
            redis.convertAndSend(RedisKeys.ORDER_EVENTS, json.writeValueAsString(event));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot encode order notification", exception);
        }
    }

    void receive(Message message, byte[] pattern) {
        try {
            Event event = json.readValue(message.getBody(), Event.class);
            TextMessage notice = new TextMessage(json.writeValueAsString(
                    new Notice(event.eventId(), event.type(), event.orderId(), event.status())));
            if ("ORDER_UPDATED".equals(event.type()) || "NEW_ORDER".equals(event.type())) {
                dispatch(new Audience(false, event.userId()), notice);
            }
            if ("NEW_ORDER".equals(event.type()) || "ORDER_URGED".equals(event.type()) || "ORDER_UPDATED".equals(event.type())) {
                dispatch(new Audience(true, event.merchantId()), notice);
            }
        } catch (IOException exception) {
            log.warn("Invalid order notification payload");
        }
    }

    @Scheduled(fixedDelay = 15_000)
    public void reapIdleSockets() {
        Instant deadline = clock.instant().minus(Duration.ofSeconds(65));
        connections.values().forEach(bucket -> bucket.values().forEach(connection -> {
            if (connection.lastSeen.isBefore(deadline)) {
                close(connection, CloseStatus.SESSION_NOT_RELIABLE);
            }
        }));
    }

    private void dispatch(Audience audience, TextMessage notice) {
        Map<String, Connection> bucket = connections.get(audience);
        if (bucket != null) {
            bucket.values().forEach(connection -> {
                if (authorized(connection)) {
                    send(connection, notice);
                }
            });
        }
    }

    private boolean authorized(Connection connection) {
        try {
            Principal current = auth.authenticateSession(connection.authSessionId);
            if (Audience.forPrincipal(current).equals(connection.audience)) {
                return true;
            }
        } catch (DomainException exception) {
            metrics.counter("campusfood.socket.auth_failure", "reason", exception.code()).increment();
        } catch (DataAccessException exception) {
            metrics.counter("campusfood.socket.auth_failure", "reason", "ACCOUNT_LOOKUP").increment();
        }
        close(connection, CloseStatus.POLICY_VIOLATION);
        return false;
    }

    private void send(Connection connection, TextMessage message) {
        boolean open = connection.session.isOpen();
        try {
            if (open) {
                connection.session.sendMessage(message);
                return;
            }
        } catch (IOException | RuntimeException exception) {
            metrics.counter("campusfood.socket.send_failure").increment();
        }
        close(connection, CloseStatus.SESSION_NOT_RELIABLE);
    }

    private void close(Connection connection, CloseStatus status) {
        remove(connection);
        try {
            if (connection.session.isOpen()) {
                connection.session.close(status);
            }
        } catch (IOException exception) {
            log.debug("Failed to close disconnected socket {}", connection.session.getId());
        }
    }

    private void remove(Connection connection) {
        connections.computeIfPresent(connection.audience, (ignored, bucket) -> {
            bucket.remove(connection.session.getId(), connection);
            return bucket.isEmpty() ? null : bucket;
        });
    }

    private record Event(String eventId, String type, long orderId, long merchantId, long userId, String status) {
    }

    private record Notice(String eventId, String type, long orderId, String status) {
    }

    private record Audience(boolean merchant, long id) {
        static Audience forPrincipal(Principal principal) {
            return principal.role() == Role.USER
                    ? new Audience(false, principal.id()) : new Audience(true, principal.merchantId());
        }
    }

    private static final class Connection {
        private final Audience audience;
        private final String authSessionId;
        private final ConcurrentWebSocketSessionDecorator session;
        private volatile Instant lastSeen;

        private Connection(Audience audience, String authSessionId, ConcurrentWebSocketSessionDecorator session, Instant lastSeen) {
            this.audience = audience;
            this.authSessionId = authSessionId;
            this.session = session;
            this.lastSeen = lastSeen;
        }
    }
}
