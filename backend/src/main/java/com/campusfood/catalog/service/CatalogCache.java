package com.campusfood.catalog.service;

import com.campusfood.common.RedisKeys;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
public class CatalogCache {
    private static final String EMPTY = "~";
    private final StringRedisTemplate redis;
    private final ObjectProvider<RedissonClient> locks;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final boolean enabled;

    public CatalogCache(StringRedisTemplate redis, ObjectProvider<RedissonClient> locks, ObjectMapper json,
                        MeterRegistry metrics, @Value("${campusfood.cache.enabled:true}") boolean enabled) {
        this.redis = redis;
        this.locks = locks;
        this.json = json;
        this.metrics = metrics;
        this.enabled = enabled;
    }

    public <T> T value(long merchantId, String key, Class<T> type, Supplier<T> loader) {
        return get(merchantId, key, json.constructType(type), loader);
    }

    public <T> List<T> list(long merchantId, String key, Class<T> type, Supplier<List<T>> loader) {
        return get(merchantId, key, json.getTypeFactory().constructCollectionType(List.class, type), loader);
    }

    private <T> T get(long merchantId, String suffix, JavaType type, Supplier<T> loader) {
        if (!enabled) {
            return load(loader);
        }
        String key;
        try {
            String generation = generation(merchantId);
            if (generation == null) {
                return fallback(loader, "generation");
            }
            key = RedisKeys.catalogEntry(merchantId, generation, suffix);
            Lookup<T> hit = lookup(key, type);
            if (hit.found()) {
                metrics.counter("campusfood.catalog.cache.hit").increment();
                return hit.value();
            }
        } catch (DataAccessException exception) {
            return fallback(loader, "read");
        }
        metrics.counter("campusfood.catalog.cache.miss").increment();

        RLock lock;
        boolean acquired;
        try {
            lock = locks.getObject().getLock(RedisKeys.cacheLock(key));
            acquired = lock.tryLock(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return fallback(loader, "interrupted");
        } catch (RedisException | BeansException exception) {
            return fallback(loader, "lock");
        }
        if (!acquired) {
            try {
                Lookup<T> hit = lookup(key, type);
                if (hit.found()) {
                    return hit.value();
                }
            } catch (DataAccessException exception) {
                return fallback(loader, "read");
            }
            // 锁等待耗尽的请求只读数据库，避免和持锁请求交错回填。
            return fallback(loader, "lock_busy");
        }

        try {
            Lookup<T> hit;
            try {
                hit = lookup(key, type);
            } catch (DataAccessException exception) {
                return fallback(loader, "read");
            }
            if (hit.found()) {
                return hit.value();
            }
            T value = load(loader);
            refill(key, lock, value);
            return value;
        } finally {
            try {
                lock.unlock();
            } catch (RedisException | IllegalMonitorStateException exception) {
                metrics.counter("campusfood.catalog.cache.unlock_failure").increment();
            }
        }
    }

    private String generation(long merchantId) {
        String key = RedisKeys.catalogGeneration(merchantId);
        String existing = redis.opsForValue().get(key);
        if (existing != null) {
            return existing;
        }
        String next = UUID.randomUUID().toString();
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, next)) ? next : redis.opsForValue().get(key);
    }

    private <T> Lookup<T> lookup(String key, JavaType type) {
        String value = redis.opsForValue().get(key);
        if (value == null) {
            return new Lookup<>(false, null);
        }
        if (EMPTY.equals(value)) {
            return new Lookup<>(true, null);
        }
        try {
            return new Lookup<>(true, json.readValue(value, type));
        } catch (JsonProcessingException exception) {
            metrics.counter("campusfood.catalog.cache.decode_failure").increment();
            return new Lookup<>(false, null);
        }
    }

    private <T> void refill(String key, RLock lock, T value) {
        try {
            if (lock.isHeldByCurrentThread()) {
                var seconds = value == null ? ThreadLocalRandom.current().nextLong(12, 23)
                        : ThreadLocalRandom.current().nextLong(100, 161);
                redis.opsForValue().set(key, value == null ? EMPTY : json.writeValueAsString(value), Duration.ofSeconds(seconds));
            }
        } catch (DataAccessException | RedisException | JsonProcessingException exception) {
            metrics.counter("campusfood.catalog.cache.refill_failure").increment();
        }
    }

    private <T> T load(Supplier<T> loader) {
        metrics.counter("campusfood.catalog.cache.load").increment();
        return loader.get();
    }

    private <T> T fallback(Supplier<T> loader, String reason) {
        metrics.counter("campusfood.catalog.cache.fallback", "reason", reason).increment();
        return load(loader);
    }

    private record Lookup<T>(boolean found, T value) {
    }
}
