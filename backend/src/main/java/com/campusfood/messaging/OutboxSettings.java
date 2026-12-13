package com.campusfood.messaging;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("campusfood.messaging")
public record OutboxSettings(@Positive int batchSize, @Positive int leaseSeconds, @Positive int maxAttempts,
                             @Positive int corePoolSize, @Positive int maximumPoolSize, @Positive int queueCapacity,
                             @Positive int keepAliveSeconds, @NotBlank String threadNamePrefix,
                             @Min(10) int outboxDelayMs, @Min(1000) int metricsIntervalMs) {
    @AssertTrue(message = "Outbox 核心线程数不能超过最大线程数")
    public boolean isPoolSizeValid() {
        return corePoolSize <= maximumPoolSize;
    }
}
