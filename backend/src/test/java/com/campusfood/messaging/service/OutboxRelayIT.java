package com.campusfood.messaging.service;

import com.campusfood.messaging.OutboxSettings;
import com.campusfood.messaging.mapper.OutboxMapper;
import com.campusfood.messaging.mapper.OutboxMapper.Job;
import com.campusfood.messaging.model.EventType;
import com.campusfood.messaging.model.Events;
import com.campusfood.messaging.model.OutboxStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.session.Configuration;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.campusfood.messaging.RocketConfiguration.SALES_GROUP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Testcontainers(disabledWithoutDocker = true)
class OutboxRelayIT {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.44");
    private static OutboxMapper mapper;
    private static JdbcTemplate db;
    private static DataSourceTransactionManager manager;
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final RocketPublisher publisher = mock(RocketPublisher.class);

    @BeforeAll
    static void setup() throws Exception {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(source).target("6").load().migrate();
        db = new JdbcTemplate(source);
        db.update("INSERT INTO merchant (id,name) VALUES (1,'校园餐厅')");
        db.update("""
                INSERT INTO message_outbox (id,business_id,merchant_id,event_type,payload,status)
                VALUES ('legacy',1,1,'COUPON_CLAIM','{}','PENDING'), ('done',1,1,'NEW_ORDER','{}','SENT')
                """);
        Flyway.configure().dataSource(source).load().migrate();
        manager = new DataSourceTransactionManager(source);
        var configuration = new Configuration();
        configuration.setArgNameBasedConstructorAutoMapping(true);
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(OutboxMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        mapper = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject())).getMapper(OutboxMapper.class);
    }

    @AfterEach
    void finish() {
        assertThat(db.queryForObject("SELECT attempts FROM message_outbox WHERE id='legacy'", Integer.class)).isZero();
        // 仅清理该 Testcontainers 用例创建的行，保留升级前的两条基准记录。
        db.update("DELETE FROM message_outbox WHERE id NOT IN ('legacy','done')");
        metrics.close();
    }

    private OutboxRelay relay(OutboxMapper jobs, SimpleMeterRegistry meters) {
        // 核心线程少于上限，普通队列足以装下整个批次。验证仍能扩到三个发送线程。
        var settings = new OutboxSettings(8, 30, 8, 1, 3, 16, 60, "outbox-test-", 500, 15000);
        return new OutboxRelay(jobs, manager, publisher, JSON, meters, settings);
    }

    private String pending(long id) throws Exception {
        var event = new Events(UUID.randomUUID().toString(), EventType.NEW_ORDER, id, 1, 2L, "PAID", Instant.now());
        mapper.insert(event.id(), event, JSON.writeValueAsString(event));
        return event.id();
    }

    private int count(String condition) {
        return db.queryForObject("SELECT COUNT(*) FROM message_outbox WHERE " + condition, Integer.class);
    }

    private double outcome(String result) {
        return metrics.get("campusfood.outbox.relay").tag("result", result).counter().count();
    }

    @Test
    void twoRelaysTakeDisjointBatchesWhileFirstRowIsLocked() throws Exception {
        String locked = pending(1);
        var others = List.of(pending(2), pending(3), pending(4), pending(5));
        db.update("UPDATE message_outbox SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE id=?", locked);
        try (var a = relay(mapper, metrics); var b = relay(mapper, new SimpleMeterRegistry());
             var threads = Executors.newFixedThreadPool(2)) {
            new TransactionTemplate(manager).executeWithoutResult(tx -> {
                assertThat(mapper.lockDue(1)).extracting(Job::id).containsExactly(locked);
                var first = threads.submit(() -> a.claim(2, "owner-a"));
                var second = threads.submit(() -> b.claim(2, "owner-b"));
                try {
                    var left = first.get(4, TimeUnit.SECONDS);
                    var right = second.get(4, TimeUnit.SECONDS);
                    assertThat(left).hasSize(2);
                    assertThat(right).hasSize(2);
                    assertThat(java.util.stream.Stream.concat(left.stream(), right.stream()).map(Job::id))
                            .containsExactlyInAnyOrderElementsOf(others);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            assertThat(b.claim(8, "next")).extracting(Job::id).containsExactly(locked);
            assertThat(a.claim(8, "none")).isEmpty();
            assertThat(count("status='SENDING' AND attempts=1 AND lease_token IS NOT NULL")).isEqualTo(5);
        }
    }

    @Test
    void partialLeaseUpdateRollsBackWholeBatch() throws Exception {
        pending(1);
        pending(2);
        var broken = mock(OutboxMapper.class, delegatesTo(mapper));
        doAnswer(call -> {
            List<String> ids = call.getArgument(0);
            return mapper.lease(List.of(ids.getFirst()), call.getArgument(1), 30, 8);
        }).when(broken).lease(anyList(), anyString(), anyInt(), anyInt());
        try (var relay = relay(broken, metrics)) {
            assertThatThrownBy(() -> relay.claim(2, "lost")).isInstanceOf(IllegalStateException.class);
            assertThat(count("relay_active=1 AND status='PENDING' AND attempts=0 AND lease_token IS NULL")).isEqualTo(2);
        }
    }

    @Test
    void expiredBatchRecoversButOldResultsAndReleasesCannotOverwriteNewLease() throws Exception {
        String id = pending(1);
        pending(2);
        try (var relay = relay(mapper, metrics)) {
            assertThat(relay.claim(2, "old")).hasSize(2);
            assertThat(relay.claim(2, "early")).isEmpty();
            db.update("UPDATE message_outbox SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE lease_token='old'");
            relay.sample();
            assertThat(metrics.get("campusfood.outbox.due").gauge().value()).isEqualTo(2);
            assertThat(relay.claim(2, "new")).extracting(Job::attempts).containsExactly(1, 1);
            assertThat(mapper.sent(id, "old")).isZero();
            assertThat(mapper.failed(id, "old", OutboxStatus.DEAD, 0, "旧失败")).isZero();
            assertThat(mapper.releaseUnsent(id, "old", 0)).isZero();
            assertThat(mapper.sent(id, "new")).isOne();
            assertThat(mapper.sent(id, "new")).isZero();
            assertThat(count("status='SENDING' AND attempts=2 AND lease_token='new'")).isOne();
        }
    }

    @Test
    void boundedConcurrentSendAndWorkerWakeupWithoutKeepingTransactionOpen() throws Exception {
        for (int i = 1; i <= 5; i++) pending(i);
        var started = new CountDownLatch(3);
        var freeOne = new CountDownLatch(1);
        var freeOthers = new CountDownLatch(1);
        Set<String> threads = ConcurrentHashMap.newKeySet();
        var transactionOpen = new AtomicBoolean();
        doAnswer(call -> {
            Events event = call.getArgument(1);
            threads.add(Thread.currentThread().getName());
            if (TransactionSynchronizationManager.isActualTransactionActive()) transactionOpen.set(true);
            started.countDown();
            (event.businessId() == 1 ? freeOne : freeOthers).await(6, TimeUnit.SECONDS);
            return null;
        }).when(publisher).publish(anyString(), any(), isNull());
        try (var relay = relay(mapper, metrics)) {
            relay.start();
            try {
                assertThat(started.await(4, TimeUnit.SECONDS)).isTrue();
                assertThat(threads).hasSize(3).allMatch(name -> name.startsWith("outbox-test-"));
                assertThat(transactionOpen).isFalse();
                relay.sample();
                assertThat(metrics.get("campusfood.outbox.pool.active").gauge().value()).isEqualTo(3);
                assertThat(metrics.get("campusfood.outbox.pool.queued").gauge().value()).isZero();
                assertThat(metrics.get("campusfood.outbox.sending").gauge().value()).isEqualTo(3);
                assertThat(metrics.get("campusfood.outbox.pending").gauge().value()).isEqualTo(2);
                assertThat(count("relay_active=1 AND status='PENDING' AND attempts=0")).isEqualTo(2);
                freeOne.countDown();
                await().atMost(Duration.ofSeconds(3)).until(() -> count("status='SENDING' AND business_id=4") == 1);
                assertThat(count("status='SENDING'")).isEqualTo(3);
            } finally {
                freeOne.countDown();
                freeOthers.countDown();
            }
            await().atMost(Duration.ofSeconds(4)).until(() -> outcome("sent") == 5);
            assertThat(count("status='SENT' AND attempts=1 AND lease_token IS NULL")).isEqualTo(5);
            assertThat(metrics.get("campusfood.outbox.send").timer().count()).isEqualTo(5);
        }
    }

    @Test
    void oneFailureDoesNotBlockSiblingsAndRetriesRespectBudget() throws Exception {
        String retry = pending(1);
        String finalAttempt = pending(2);
        String replay = pending(3);
        db.update("UPDATE message_outbox SET attempts=7 WHERE id=?", finalAttempt);
        db.update("UPDATE message_outbox SET target_group=? WHERE id=?", SALES_GROUP, replay);
        doThrow(new IllegalStateException("模拟发送结果未知")).when(publisher).publish(anyString(), any(), isNull());
        try (var relay = relay(mapper, metrics)) {
            relay.start();
            await().atMost(Duration.ofSeconds(4)).until(() ->
                    outcome("retry") == 1 && outcome("dead") == 1 && outcome("sent") == 1);
            assertThat(count("status='DEAD' AND attempts=8 AND lease_token IS NULL")).isOne();
            assertThat(outcome("failed")).isEqualTo(2);
            assertThat(db.queryForObject("""
                    SELECT status='PENDING' AND attempts=1 AND lease_token IS NULL AND
                           next_attempt_at >= created_at + INTERVAL 2 SECOND
                    FROM message_outbox WHERE id=?
                    """, Boolean.class, retry)).isTrue();
            verify(publisher).publish(eq(replay), argThat(event -> event.id().equals(replay)), eq(SALES_GROUP));
            db.update("UPDATE message_outbox SET next_attempt_at=UTC_TIMESTAMP(6) WHERE id=?", retry);
            await().atMost(Duration.ofSeconds(3)).until(() -> outcome("retry") == 2);
            assertThat(db.queryForObject("""
                    SELECT attempts=2 AND next_attempt_at >= created_at + INTERVAL 4 SECOND
                    FROM message_outbox WHERE id=?
                    """, Boolean.class, retry)).isTrue();
        }
    }

    @Test
    void lastAttemptLostBeforeConfirmationIsArchivedWithoutNinthSend() throws Exception {
        String id = pending(1);
        db.update("UPDATE message_outbox SET status='SENDING',lease_token='lost',attempts=8 WHERE id=?", id);
        try (var relay = relay(mapper, metrics)) {
            relay.start();
            await().atMost(Duration.ofSeconds(3)).until(() -> outcome("dead") == 1);
            verifyNoInteractions(publisher);
            assertThat(count("status='DEAD' AND attempts=8 AND lease_token IS NULL")).isOne();
        }
    }

    @Test
    void slowWorkerLosesLeaseAndShutdownWaitsForItsLateReceipt() throws Exception {
        String id = pending(1);
        var inSend = new CountDownLatch(1);
        var receipt = new CountDownLatch(1);
        doAnswer(call -> {
            inSend.countDown();
            receipt.await(6, TimeUnit.SECONDS);
            return null;
        }).when(publisher).publish(eq(id), any(), isNull());
        try (var original = relay(mapper, metrics); var other = relay(mapper, new SimpleMeterRegistry());
             var closer = Executors.newSingleThreadExecutor()) {
            original.start();
            try {
                assertThat(inSend.await(3, TimeUnit.SECONDS)).isTrue();
                var stopped = closer.submit(original::close);
                var executor = (ThreadPoolExecutor) ReflectionTestUtils.getField(original, "senders");
                await().atMost(Duration.ofSeconds(2)).until(Objects.requireNonNull(executor)::isShutdown);
                assertThat(stopped.isDone()).isFalse();
                db.update("UPDATE message_outbox SET next_attempt_at=UTC_TIMESTAMP(6) WHERE id=?", id);
                assertThat(other.claim(1, "takeover")).extracting(Job::id).containsExactly(id);
                assertThat(mapper.failed(id, "takeover", OutboxStatus.PENDING, 4, "新租约重试")).isOne();
                receipt.countDown();
                stopped.get(3, TimeUnit.SECONDS);
                assertThat(outcome("stale")).isOne();
                assertThat(count("status='PENDING' AND attempts=2 AND last_error='新租约重试'")).isOne();
            } finally {
                receipt.countDown();
            }
        }
    }

    @Test
    void rejectedTaskReleasesLeaseAndRestoresAttemptCount() throws Exception {
        String id = pending(1);
        try (var relay = relay(mapper, metrics)) {
            var executor = (ThreadPoolExecutor) ReflectionTestUtils.getField(relay, "senders");
            Objects.requireNonNull(executor).shutdown();
            relay.start();
            await().atMost(Duration.ofSeconds(3)).until(() ->
                    metrics.get("campusfood.outbox.pool.rejected").counter().count() >= 1 &&
                    count("relay_active=1 AND status='PENDING' AND attempts=0 AND lease_token IS NULL") == 1);
            verifyNoInteractions(publisher);
            db.update("UPDATE message_outbox SET next_attempt_at=UTC_TIMESTAMP(6) WHERE id=?", id);
            assertThat(relay.claim(1, "recovery")).extracting(Job::id).containsExactly(id);
        }
    }
}
