package com.campusfood.websocket;

import com.campusfood.auth.service.AuthService;
import com.campusfood.common.DomainException;
import com.campusfood.common.RedisKeys;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

@Configuration
@EnableWebSocket
public class SocketConfig implements WebSocketConfigurer {
    private static final Logger log = LoggerFactory.getLogger(SocketConfig.class);
    private final OrderSocket sockets;
    private final AuthService auth;

    public SocketConfig(OrderSocket sockets, AuthService auth) {
        this.sockets = sockets;
        this.auth = auth;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(sockets, "/ws/orders").addInterceptors(new TicketHandshake(auth));
    }

    @Bean(destroyMethod = "shutdownNow")
    ExecutorService socketDispatchExecutor(MeterRegistry metrics) {
        return new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(256),
                Thread.ofPlatform().name("order-notification-", 0).factory(),
                (task, executor) -> metrics.counter("campusfood.socket.dispatch_dropped").increment());
    }

    @Bean
    RedisMessageListenerContainer orderSocketEvents(RedisConnectionFactory factory, ExecutorService socketDispatchExecutor) {
        var container = new RedisMessageListenerContainer() {
            @Override
            public boolean isAutoStartup() {
                return false;
            }
        };
        container.setConnectionFactory(factory);
        container.setMaxSubscriptionRegistrationWaitingTime(1500);
        container.setTaskExecutor(socketDispatchExecutor);
        // 使用单独的执行器维持订阅，避免耗时的 WebSocket 客户端写入占住订阅连接。
        container.setSubscriptionExecutor(task -> Thread.ofVirtual().name("order-notification-subscription").start(task));
        container.addMessageListener(sockets::receive, new ChannelTopic(RedisKeys.ORDER_EVENTS));
        return container;
    }

    @Bean
    OrderSubscription orderSubscription(RedisMessageListenerContainer orderSocketEvents) {
        return new OrderSubscription(orderSocketEvents);
    }

    static class OrderSubscription {
        private final RedisMessageListenerContainer container;

        OrderSubscription(RedisMessageListenerContainer container) {
            this.container = container;
        }

        @Scheduled(fixedDelay = 5000)
        public void connect() {
            if (container.isRunning()) {
                return;
            }
            try {
                // 订阅的首次握手从应用启动移到定时线程，Redis 故障时公开菜单仍可回源。
                container.start();
            } catch (RuntimeException exception) {
                container.stop();
                log.warn("Order subscription will retry: {}", exception.getMessage());
            }
        }
    }

    private record TicketHandshake(AuthService auth) implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                        WebSocketHandler handler, Map<String, Object> attributes) {
            String ticket = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams().getFirst("ticket");
            try {
                attributes.put(OrderSocket.PRINCIPAL, auth.consumeWsTicket(ticket));
                return true;
            } catch (DomainException exception) {
                response.setStatusCode(exception.status());
                return false;
            }
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Exception exception) {
        }
    }
}
