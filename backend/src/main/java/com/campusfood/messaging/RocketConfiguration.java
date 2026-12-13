package com.campusfood.messaging;

import com.campusfood.messaging.model.Events;
import java.time.Duration;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration
public class RocketConfiguration {
    public static final String TIMEOUT_TOPIC = "campusfood_order_timeout";
    public static final String EVENTS_TOPIC = "campusfood_order_events";
    public static final String CONSUMER_GROUP = "campusfood_order_consumers";
    public static final String POINTS_GROUP = "campusfood_points_consumers";
    public static final String SALES_GROUP = "campusfood_sales_consumers";
    public static final String TARGET_GROUP = "targetGroup";

    public static boolean subscribesTo(String group, Events event) {
        return CONSUMER_GROUP.equals(group)
                || ((POINTS_GROUP.equals(group) || SALES_GROUP.equals(group)) && event.affectsSettlement());
    }

    @Bean
    ClientServiceProvider rocketClient() {
        return ClientServiceProvider.loadService();
    }

    @Bean
    ClientConfiguration rocketClientConfiguration(@Value("${campusfood.messaging.endpoints}") String endpoints) {
        return ClientConfiguration.newBuilder().setEndpoints(endpoints)
                .setRequestTimeout(Duration.ofSeconds(3)).enableSsl(false).build();
    }

    @Bean(destroyMethod = "close")
    @Lazy
    Producer rocketProducer(ClientServiceProvider client, ClientConfiguration configuration) throws ClientException {
        return client.newProducerBuilder().setClientConfiguration(configuration).setMaxAttempts(1)
                .setTopics(TIMEOUT_TOPIC, EVENTS_TOPIC).build();
    }
}
