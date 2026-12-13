package com.campusfood;

import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.order.service.PaymentLookup;
import com.campusfood.points.mapper.PointsMapper;
import com.campusfood.points.model.Points;
import com.campusfood.points.service.PointsService;
import com.campusfood.sales.mapper.SalesMapper;
import com.campusfood.sales.service.RankingService;
import com.campusfood.sales.service.SalesService;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringJUnitConfig(PaymentProjectionMySqlIT.Config.class)
@Testcontainers(disabledWithoutDocker = true)
class PaymentProjectionMySqlIT {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.44")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true")
            .withUrlParam("allowPublicKeyRetrieval", "true");
    static final LocalDate DAY = LocalDate.of(2026, 12, 13);
    @Autowired JdbcTemplate db;
    @Autowired PointsService points;
    @Autowired SalesService sales;
    @Autowired RankingService ranking;

    @Test
    void v5BackfillIncludesRefundHistoryAndOldReplayRemainsScoped() {
        // 同店两笔历史支付，一笔已退。再次消费也不能重复累计。
        for (long id : List.of(11L, 12L)) reconcile(id, 1);
        assertThat(points.get(1).balance()).isEqualTo(26);
        assertThat(points.get(1).entries()).hasSize(3);
        assertDay(1, 1);
        assertThat(db.queryForObject("SELECT status FROM sales_order_record WHERE order_id=12", String.class))
                .isEqualTo("REFUNDED");
        assertThat(db.queryForObject("SELECT target_group FROM message_outbox WHERE id='legacy'", String.class))
                .isEqualTo("campusfood_order_consumers");
        verify(rankingMock(), never()).invalidate(1, DAY);
    }

    @Test
    void simultaneousRedeliveryAndNextDayRefundUseOriginalPaymentDate() throws Exception {
        paid(db, 21, 2, false);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> reconcile(21, 2));
            var duplicate = pool.submit(() -> reconcile(21, 2));
            first.get();
            duplicate.get();
        }
        var wallet = points.get(2);
        assertThat(wallet.balance()).isEqualTo(26);
        assertThat(wallet.entries()).hasSize(1);
        assertThat(wallet.entries().getFirst().createdAt()).isEqualTo(Instant.parse("2026-12-12T16:30:00Z"));
        assertDay(2, 1);
        refund(db, 21);
        reconcile(21, 2);
        reconcile(21, 2);
        assertThat(points.get(2).balance()).isZero();
        assertThat(points.get(2).entries()).extracting(Points.Entry::delta).containsExactly(-26L, 26L);
        assertDay(2, 0);
        assertThat(count("merchant_daily_sales", "merchant_id=2")).isOne();
        verify(rankingMock(), times(2)).invalidate(2, DAY);
    }

    @Test
    void refundFirstAndLatePaymentNeverDecreaseAnotherOrdersSales() {
        paid(db, 31, 3, false);
        reconcile(31, 3);
        paid(db, 32, 3, true);
        reconcile(32, 3);
        reconcile(32, 3);
        assertDay(3, 1);
        assertThat(points.get(3).balance()).isEqualTo(26);
        assertThat(count("points_ledger", "order_id=32")).isEqualTo(2);
        assertThat(count("sales_order_record", "order_id=32 AND status='REFUNDED'")).isOne();
        verify(rankingMock()).invalidate(3, DAY);
    }

    @Test
    void failedItemWriteRollsBackOrderAndDailyTotalsThenRetryCountsOnce() {
        paid(db, 41, 4, false);
        db.execute("ALTER TABLE merchant_daily_item_sales ADD CONSTRAINT ck_test_fail CHECK (merchant_id <> 4 OR item_type <> 'SETMEAL')");
        try {
            points.reconcile(41, 4, 4);
            assertThatThrownBy(() -> sales.reconcile(41, 4, 4)).isInstanceOf(DataAccessException.class);
            assertThat(points.get(4).balance()).isEqualTo(26);
            assertThat(count("sales_order_record", "order_id=41")).isZero();
            assertThat(count("merchant_daily_sales", "merchant_id=4")).isZero();
            assertThat(count("merchant_daily_item_sales", "merchant_id=4")).isZero();
            verify(rankingMock(), never()).invalidate(4, DAY);
        } finally {
            db.execute("ALTER TABLE merchant_daily_item_sales DROP CHECK ck_test_fail");
        }
        reconcile(41, 4);
        assertDay(4, 1);
        verify(rankingMock()).invalidate(4, DAY);
    }

    @Test
    void unpaidCancellationAndForeignEventsHaveNoEffects() {
        paid(db, 51, 5, false);
        assertThatThrownBy(() -> points.reconcile(51, 5, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sales.reconcile(51, 1, 5)).isInstanceOf(IllegalStateException.class);
        db.update("""
                INSERT INTO orders (id, user_id, merchant_id, request_key, status, subtotal, discount, total, remark,
                                    created_at, expire_at, updated_at)
                VALUES (52,5,5,'cancel','CANCELLED',1,0,1,'',UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        reconcile(52, 5);
        assertThat(points.get(5).entries()).isEmpty();
        assertThat(count("sales_order_record", "order_id IN (51,52)")).isZero();
        assertThat(count("merchant_daily_sales", "merchant_id=5")).isZero();
    }

    @Test
    void walletSumsAllEntriesAndOnlyReturnsLatestTwenty() {
        for (int id = 60; id < 81; id++) {
            paid(db, id, 6, false);
            points.reconcile(id, 6, 6);
        }
        var wallet = points.get(6);
        assertThat(wallet.balance()).isEqualTo(21 * 26);
        assertThat(wallet.entries()).hasSize(20);
        assertThat(wallet.entries().getFirst().orderId()).isEqualTo(80);
        assertThat(wallet.entries().getLast().orderId()).isEqualTo(61);
    }

    private RankingService rankingMock() {
        return AopTestUtils.getUltimateTargetObject(ranking);
    }

    private void reconcile(long orderId, long owner) {
        points.reconcile(orderId, owner, owner);
        sales.reconcile(orderId, owner, owner);
    }

    private long count(String table, String where) {
        return db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + where, Long.class);
    }

    private void assertDay(long merchant, int paid) {
        assertThat(db.queryForObject("SELECT revenue FROM merchant_daily_sales WHERE merchant_id=? AND sales_date=?",
                BigDecimal.class, merchant, DAY)).isEqualByComparingTo(paid == 1 ? "26.25" : "0");
        assertThat(db.queryForObject("SELECT paid_orders FROM merchant_daily_sales WHERE merchant_id=? AND sales_date=?",
                Integer.class, merchant, DAY)).isEqualTo(paid);
        assertThat(db.queryForList("""
                SELECT quantity FROM merchant_daily_item_sales WHERE merchant_id=? AND sales_date=? AND item_id=7
                ORDER BY item_type
                """, Integer.class, merchant, DAY)).containsExactly(2 * paid, paid);
    }

    private static void paid(JdbcTemplate db, int id, int owner, boolean refunded) {
        db.update("""
                INSERT INTO orders (id,user_id,merchant_id,request_key,status,subtotal,discount,total,remark,
                                    created_at,expire_at,paid_at,updated_at)
                VALUES (?,?,?,UUID(),'PAID',31.75,5.50,26.25,'','2026-12-12 16:25','2026-12-12 16:40',
                        '2026-12-12 16:30','2026-12-12 16:30')
                """, id, owner, owner);
        db.update("""
                INSERT INTO order_detail (order_id,item_type,item_id,item_name,unit_price,quantity)
                VALUES (?,'DISH',7,'菜品',10,2),(?,'SETMEAL',7,'套餐',11.75,1)
                """, id, id);
        db.update("""
                INSERT INTO payment_record (order_id,payment_reference,amount,status,paid_at)
                SELECT id,UUID(),total,'SUCCEEDED',paid_at FROM orders WHERE id=?
                """, id);
        if (refunded) refund(db, id);
    }

    private static void refund(JdbcTemplate db, int id) {
        db.update("UPDATE orders SET status='CANCELLED' WHERE id=?", id);
        db.update("UPDATE payment_record SET status='REFUNDED', refunded_at='2026-12-13 17:30' WHERE order_id=?", id);
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    @Import({PaymentLookup.class, PointsService.class, SalesService.class})
    @MapperScan(basePackageClasses = {OrderMapper.class, PointsMapper.class, SalesMapper.class}, annotationClass = Mapper.class)
    static class Config {
        @Bean
        DataSource dataSource() {
            var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
            Flyway.configure().dataSource(source).target("5").load().migrate();
            var db = new JdbcTemplate(source);
            for (int id = 1; id <= 6; id++) {
                db.update("INSERT INTO merchant (id,name) VALUES (?,?)", id, "商店" + id);
                db.update("INSERT INTO `user` (id,username,display_name,password_hash) VALUES (?,?,?,?)",
                        id, "user" + id, "学生", "test");
            }
            paid(db, 11, 1, false);
            paid(db, 12, 1, true);
            db.update("INSERT INTO message_outbox (id,business_id,merchant_id,event_type,payload) VALUES ('legacy',11,1,'NEW_ORDER','{}')");
            db.update("""
                    INSERT INTO message_dead_letter (id,event_id,business_id,merchant_id,event_type,payload,attempts,
                                                     last_error,replayed_at,replay_outbox_id)
                    VALUES ('old','event',11,1,'NEW_ORDER','{}',5,'test',UTC_TIMESTAMP(),'legacy')
                    """);
            Flyway.configure().dataSource(source).load().migrate();
            return source;
        }

        @Bean
        SqlSessionFactory sqlSessionFactory(DataSource dataSource) throws Exception {
            var configuration = new org.apache.ibatis.session.Configuration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.setArgNameBasedConstructorAutoMapping(true);
            var bean = new SqlSessionFactoryBean();
            bean.setDataSource(dataSource);
            bean.setConfiguration(configuration);
            return bean.getObject();
        }

        @Bean JdbcTemplate jdbc(DataSource source) { return new JdbcTemplate(source); }
        @Bean DataSourceTransactionManager tx(DataSource source) { return new DataSourceTransactionManager(source); }
        @Bean RankingService ranking() { return mock(RankingService.class); }
    }
}
