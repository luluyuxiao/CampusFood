package com.campusfood.common;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import java.time.Clock;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

@Configuration
public class InfrastructureConfig {
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    BCryptPasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(11);
    }

    @Bean(destroyMethod = "shutdown")
    @Lazy
    RedissonClient cacheLockClient(RedisProperties redis) {
        Config config = new Config();
        var server = config.useSingleServer()
                .setAddress("redis://" + redis.getHost() + ":" + redis.getPort())
                .setDatabase(redis.getDatabase())
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(8)
                .setSubscriptionConnectionMinimumIdleSize(1)
                .setSubscriptionConnectionPoolSize(4)
                .setConnectTimeout(400)
                .setTimeout(450)
                .setRetryAttempts(0);
        if (redis.getPassword() != null && !redis.getPassword().isBlank()) {
            server.setPassword(redis.getPassword());
        }
        return Redisson.create(config);
    }

    @Bean
    Executor cacheMaintenanceExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("catalog-maintenance-");
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(64);
        // 队列满时数据库中的待失效记录仍会被定时任务扫描。
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());
        return executor;
    }

    @Bean
    OpenAPI campusFoodOpenApi() {
        return new OpenAPI()
                .info(new Info().title("校园美食汇 API").version("1.0").description("校园点餐与商家管理接口，支付使用本地模拟流水。"))
                .components(new Components().addSecuritySchemes("bearerAuth",
                        new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"));
    }
}
