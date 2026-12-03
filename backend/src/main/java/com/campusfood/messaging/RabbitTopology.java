package com.campusfood.messaging;

import java.util.ArrayList;
import java.util.List;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitTopology {
    @Bean
    Declarables campusFoodQueues() {
        DirectExchange events = new DirectExchange(RabbitRoutes.EVENTS);
        DirectExchange delay = new DirectExchange(RabbitRoutes.DELAY);
        DirectExchange retries = new DirectExchange(RabbitRoutes.RETRIES);
        DirectExchange dead = new DirectExchange(RabbitRoutes.DEAD);
        Queue timeout = reliable(RabbitRoutes.TIMEOUT_QUEUE, dead, RabbitRoutes.FAILED).build();
        Queue notify = reliable(RabbitRoutes.NOTIFY_QUEUE, dead, RabbitRoutes.FAILED).build();
        Queue claim = reliable(RabbitRoutes.CLAIM_QUEUE, dead, RabbitRoutes.FAILED).build();
        Queue expiration = reliable(RabbitRoutes.DELAY_QUEUE, events, RabbitRoutes.TIMEOUT).build();
        Queue failed = reliable(RabbitRoutes.DEAD_QUEUE, dead, RabbitRoutes.INVALID)
                .withArgument("x-delivery-limit", -1).build();
        Queue invalid = QueueBuilder.durable(RabbitRoutes.INVALID_QUEUE).quorum().build();

        var bindings = new ArrayList<Declarable>(List.of(events, delay, retries, dead,
                timeout, notify, claim, expiration, failed, invalid,
                BindingBuilder.bind(timeout).to(events).with(RabbitRoutes.TIMEOUT),
                BindingBuilder.bind(notify).to(events).with(RabbitRoutes.NOTIFY),
                BindingBuilder.bind(claim).to(events).with(RabbitRoutes.CLAIM),
                BindingBuilder.bind(expiration).to(delay).with(RabbitRoutes.DELAY_ORDER),
                BindingBuilder.bind(failed).to(dead).with(RabbitRoutes.FAILED),
                BindingBuilder.bind(invalid).to(dead).with(RabbitRoutes.INVALID)));
        for (String route : List.of(RabbitRoutes.TIMEOUT, RabbitRoutes.NOTIFY, RabbitRoutes.CLAIM)) {
            Queue retry = reliable("campusfood.retry." + route, events, route).ttl(1_500).build();
            bindings.add(retry);
            bindings.add(BindingBuilder.bind(retry).to(retries).with(route));
        }
        return new Declarables(bindings);
    }

    private QueueBuilder reliable(String queue, DirectExchange deadLetter, String route) {
        // quorum 的至少一次死信转发要求 reject-publish，避免目标队列暂不可用时丢掉延迟事件。
        return QueueBuilder.durable(queue).quorum()
                .deadLetterExchange(deadLetter.getName()).deadLetterRoutingKey(route)
                .withArgument("x-overflow", "reject-publish")
                .withArgument("x-dead-letter-strategy", "at-least-once");
    }
}
