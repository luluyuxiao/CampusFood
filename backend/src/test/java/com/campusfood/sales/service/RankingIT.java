package com.campusfood.sales.service;

import com.campusfood.catalog.mapper.CatalogMapper;
import com.campusfood.catalog.model.CatalogModels.ProductType;
import com.campusfood.common.DomainException;
import com.campusfood.order.mapper.OrderMapper;
import com.campusfood.sales.mapper.RankingMapper;
import com.campusfood.sales.model.TodayStats.Score;
import org.apache.ibatis.session.Configuration;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers(disabledWithoutDocker = true)
class RankingIT {
    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.44");
    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 14);
    private static final OrderMapper ORDERS = mock(OrderMapper.class);
    private static final StaticListableBeanFactory BEANS = new StaticListableBeanFactory();
    private static JdbcTemplate jdbc;
    private static RankingMapper mapper;
    private static CatalogMapper catalog;
    private static LettuceConnectionFactory connection;
    private static RedissonClient redisson;
    private static StringRedisTemplate redis;
    private static RankingCache cache;
    private static RankingService ranking;

    @BeforeAll
    static void prepare() throws Exception {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        var mapping = new Configuration();
        mapping.setMapUnderscoreToCamelCase(true);
        mapping.setArgNameBasedConstructorAutoMapping(true);
        mapping.addMapper(RankingMapper.class);
        mapping.addMapper(CatalogMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setConfiguration(mapping);
        factory.setDataSource(source);
        var sessions = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        mapper = sessions.getMapper(RankingMapper.class);
        catalog = sessions.getMapper(CatalogMapper.class);
        when(ORDERS.databaseNow()).thenReturn(LocalDateTime.of(2026, 12, 13, 16, 1));

        connection = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        var config = new Config();
        config.useSingleServer().setAddress("redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        redisson = Redisson.create(config);
        BEANS.addBean("locks", redisson);
        cache = new RankingCache(redis, BEANS.getBeanProvider(RedissonClient.class));
        ranking = new RankingService(ORDERS, mapper, catalog, cache);
    }

    @AfterAll
    static void close() {
        if (redisson != null) redisson.shutdown();
        if (connection != null) connection.destroy();
    }

    @Test
    void rebuildsAfterLossAndFiltersByBusinessDayMerchantTypeAndAvailability() {
        jdbc.update("INSERT INTO merchant (id,name) VALUES (1,'一店'),(2,'二店'),(3,'三店')");
        jdbc.update("INSERT INTO category (id,merchant_id,name) VALUES (1,1,'饭'),(2,2,'饭')");
        for (int id = 1; id <= 11; id++) {
            jdbc.update("INSERT INTO dish (id,merchant_id,category_id,name,price,stock) VALUES (?,1,1,?,10,20)",
                    id, "菜品" + id);
            item(1, "DISH", id, 12 - id);
        }
        jdbc.update("INSERT INTO setmeal (id,merchant_id,category_id,name,price,stock) VALUES (1,1,1,'套餐',15,4)");
        jdbc.update("INSERT INTO setmeal_dish VALUES (1,1,1,2)");
        item(1, "SETMEAL", 1, 11);
        jdbc.update("INSERT INTO dish (id,merchant_id,category_id,name,price,stock) VALUES (12,2,2,'二店饭',12,8)");
        item(2, "DISH", 12, 99);
        jdbc.update("INSERT INTO merchant_daily_item_sales (merchant_id,sales_date,item_type,item_id,quantity)"
                + " VALUES (1,?,'DISH',11,500)", TODAY.minusDays(1));
        jdbc.update("INSERT INTO merchant_daily_sales (merchant_id,sales_date,revenue,paid_orders)"
                + " VALUES (1,?,125.30,5),(2,?,10,1)", TODAY, TODAY);

        String key = "cf:ranking:daily:1:20261214";
        var first = ranking.today(1);
        assertThat(first).hasSize(10);
        assertThat(first.getFirst().product().type()).isEqualTo(ProductType.SETMEAL);
        assertThat(first.getFirst().product().items().getFirst().quantity()).isEqualTo(2);
        assertThat(first.get(1).product().type()).isEqualTo(ProductType.DISH);
        assertThat(redis.opsForZSet().score(key, "SETMEAL:1")).isEqualTo(11);
        assertThat(redis.opsForZSet().score(key, "DISH:1")).isEqualTo(11);
        assertThat(redis.getExpire(key)).isBetween(1L, 90L);
        assertThat(ranking.today(1)).isEqualTo(first);
        redis.delete(key);
        assertThat(ranking.today(1)).isEqualTo(first);
        assertThat(redis.opsForZSet().size(key)).isEqualTo(12);
        assertThat(ranking.today(2)).singleElement().satisfies(it -> assertThat(it.quantity()).isEqualTo(99));
        assertThat(ranking.today(3)).isEmpty();
        assertThat(ranking.overview(3).paidOrders()).isZero();

        jdbc.update("UPDATE dish SET available=FALSE WHERE id=1");
        jdbc.update("UPDATE setmeal SET price=21,stock=3 WHERE id=1");
        var visible = ranking.today(1);
        assertThat(visible).hasSize(10);
        assertThat(visible.getFirst().product().price()).isEqualByComparingTo("21");
        assertThat(visible.getFirst().product().stock()).isEqualTo(3);
        assertThat(visible.getLast().product().id()).isEqualTo(10);
        assertThat(visible).noneMatch(it -> it.product().name().equals("菜品1"));
        assertThat(ranking.overview(1).popular().get(1).product().available()).isFalse();
        assertThat(ranking.overview(1).revenue()).isEqualByComparingTo("125.30");
        assertThat(ranking.overview(2).paidOrders()).isOne();
        jdbc.update("UPDATE merchant SET enabled=FALSE WHERE id=2");
        assertThatThrownBy(() -> ranking.today(2)).isInstanceOf(DomainException.class);
    }

    @Test
    void invalidationWhileReadingMysqlPreventsPublishingOldResult() {
        String key = "cf:ranking:daily:4:20261214";
        var old = List.of(new Score(ProductType.DISH, 1, 5));
        var current = List.of(new Score(ProductType.DISH, 1, 2));
        cache.top(key, 10, () -> {
            // 模拟慢读已经取得旧快照，期间另一事务成功退款并提交失效。
            ranking.invalidate(4, TODAY);
            return old;
        });
        assertThat(redis.hasKey(key)).isFalse();
        assertThat(cache.top(key, 10, () -> current)).isEqualTo(current);
        assertThat(cache.top(key, 10, () -> old)).isEqualTo(current);
        ranking.invalidate(4, TODAY);
        assertThat(redis.hasKey(key)).isFalse();
    }

    @Test
    void redisFailureDoesNotBlockReadingSalesOrInvalidateCommittedResults() {
        jdbc.update("INSERT INTO merchant (id,name) VALUES (5,'五店')");
        jdbc.update("INSERT INTO category (id,merchant_id,name) VALUES (5,5,'汤')");
        jdbc.update("INSERT INTO dish (id,merchant_id,category_id,name,price,stock) VALUES (15,5,5,'汤',5,5)");
        item(5, "DISH", 15, 3);
        var broken = mock(StringRedisTemplate.class);
        var failure = new RedisConnectionFailureException("injected disconnect");
        when(broken.opsForZSet()).thenThrow(failure);
        when(broken.delete(anyCollection())).thenThrow(failure);
        var unavailable = new RankingCache(broken, BEANS.getBeanProvider(RedissonClient.class));
        var fallback = new RankingService(ORDERS, mapper, catalog, unavailable);
        fallback.invalidate(5, TODAY);
        assertThat(fallback.today(5)).singleElement().satisfies(it -> assertThat(it.quantity()).isEqualTo(3));
    }

    private void item(long store, String type, long id, long count) {
        jdbc.update("INSERT INTO merchant_daily_item_sales (merchant_id,sales_date,item_type,item_id,quantity)"
                + " VALUES (?,?,?,?,?)", store, TODAY, type, id, count);
    }
}
