package com.campusfood.sales.service;

import com.campusfood.catalog.model.CatalogModels.ProductType;
import com.campusfood.common.RedisKeys;
import com.campusfood.sales.model.TodayStats.Score;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Component
class RankingCache {
    private static final Logger LOG = LoggerFactory.getLogger(RankingCache.class);
    private static final Duration TTL = Duration.ofSeconds(90);
    // 回源前在临时键写本次令牌。销售事务提交后删除两键，旧回填再晚到也不能发布。
    // 空榜保留零分占位。新榜建完并带上 TTL 后再原子替换，读者不会读到半张榜。
    private static final DefaultRedisScript<Long> PUBLISH = new DefaultRedisScript<>("""
            local stage = KEYS[2]
            if redis.call('GET', stage) ~= ARGV[1] then return 0 end
            redis.call('DEL', stage)
            redis.call('ZADD', stage, 0, '~')
            redis.call('EXPIRE', stage, ARGV[2])
            for i = 3, #ARGV, 2 do
                redis.call('ZADD', stage, ARGV[i], ARGV[i+1])
            end
            if #ARGV > 2 then redis.call('ZREM', stage, '~') end
            redis.call('RENAME', stage, KEYS[1])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectProvider<RedissonClient> locks;

    RankingCache(StringRedisTemplate redis, ObjectProvider<RedissonClient> locks) {
        this.redis = redis;
        this.locks = locks;
    }

    private List<String> keys(String key) {
        // 临时键的 hash tag 与榜单完整键名一致，支持同槽 DEL / RENAME。
        return List.of(key, "{" + key + "}:building");
    }

    void invalidate(String key) {
        try {
            redis.delete(keys(key));
        } catch (RuntimeException ex) {
            LOG.warn("热销榜 {} 失效失败，等待短期缓存到期", key, ex);
        }
    }

    List<Score> top(String key, int limit, Supplier<List<Score>> load) {
        RLock lock;
        boolean acquired;
        try {
            var hit = read(key, limit);
            if (hit != null) return hit;
            lock = locks.getObject().getLock(RedisKeys.cacheLock(key));
            acquired = lock.tryLock(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return load.get();
        } catch (DataAccessException | RedisException | BeansException ex) {
            return load.get();
        }

        if (!acquired) {
            // 等锁超时只读，不在锁外回填。
            try {
                var hit = read(key, limit);
                if (hit != null) return hit;
            } catch (DataAccessException ex) {
                return load.get();
            }
            return load.get();
        }
        try {
            String token = UUID.randomUUID().toString();
            List<String> keys = keys(key);
            try {
                var hit = read(key, limit);
                if (hit != null) return hit;
                redis.opsForValue().set(keys.getLast(), token, Duration.ofSeconds(10));
            } catch (DataAccessException ex) {
                return load.get();
            }
            List<Score> scores = load.get();
            var args = new ArrayList<String>();
            args.add(token);
            args.add(Long.toString(TTL.toSeconds()));
            for (Score score : scores) {
                args.add(Long.toString(score.quantity()));
                args.add(score.member());
            }
            try {
                redis.execute(PUBLISH, keys, args.toArray());
            } catch (DataAccessException ex) {
                LOG.warn("热销榜 {} 回填失败，返回本次数据库结果", key, ex);
            }
            return scores;
        } finally {
            try {
                lock.unlock();
            } catch (RedisException | IllegalMonitorStateException ex) {
                LOG.warn("热销榜 {} 释放回填锁失败", key, ex);
            }
        }
    }

    private List<Score> read(String key, int limit) {
        var entries = redis.opsForZSet().reverseRangeWithScores(key, 0, limit - 1L);
        if (entries == null || entries.isEmpty()) return null;
        var scores = new ArrayList<Score>();
        for (var entry : entries) {
            if ("~".equals(entry.getValue())) continue;
            String[] parts = entry.getValue().split(":", 2);
            if (parts.length != 2) return null;
            try {
                scores.add(new Score(ProductType.valueOf(parts[0]), Long.parseLong(parts[1]), entry.getScore().longValue()));
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }
        return scores;
    }
}
