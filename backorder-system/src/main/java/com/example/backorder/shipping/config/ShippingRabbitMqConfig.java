package com.example.backorder.shipping.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ topology for the shipping rate pipeline.
 * Entirely additive — does not touch the existing backorder topology.
 *
 *  [ShippingRateController / any service]
 *      │  routing-key: shipping.rate.request
 *      ▼
 *  shipping.exchange  (direct, durable)
 *      │
 *      ▼
 *  shipping.rate.request.queue  ──(reject / 5-min TTL)──▶  shipping.dlx  ──▶  shipping.rate.dlq
 *      │
 *      ▼  [ShippingRateRequestConsumer, min=5 / max=20 workers]
 *
 * Message TTL = 5 minutes: a queued rate request older than this is for a shipment that
 * has already moved on. Processing it would return stale prices. Expired messages go to
 * the DLQ for ops visibility but must NOT be automatically retried.
 */
@Configuration
public class ShippingRabbitMqConfig {

    @Value("${shipping.rabbitmq.exchange}")              private String exchange;
    @Value("${shipping.rabbitmq.request-queue}")         private String requestQueue;
    @Value("${shipping.rabbitmq.request-routing-key}")   private String requestRoutingKey;
    @Value("${shipping.rabbitmq.dlx}")                   private String dlx;
    @Value("${shipping.rabbitmq.dlq}")                   private String dlq;
    @Value("${shipping.rabbitmq.dlq-routing-key}")       private String dlqRoutingKey;
    @Value("${shipping.rabbitmq.message-ttl-ms:300000}") private int messageTtlMs;
    @Value("${shipping.rabbitmq.min-workers:5}")         private int minWorkers;
    @Value("${shipping.rabbitmq.max-workers:20}")        private int maxWorkers;
    @Value("${shipping.rabbitmq.prefetch:3}")            private int prefetch;

    // ── Exchange & Queue ───────────────────────────────────────────────────────

    @Bean
    public DirectExchange shippingExchange() {
        return ExchangeBuilder.directExchange(exchange).durable(true).build();
    }

    @Bean
    public Queue shippingRateRequestQueue() {
        return QueueBuilder.durable(requestQueue)
                .withArgument("x-dead-letter-exchange", dlx)
                .withArgument("x-dead-letter-routing-key", dlqRoutingKey)
                // Stale rate requests expire and go to DLQ — do not re-process them
                .withArgument("x-message-ttl", messageTtlMs)
                .build();
    }

    @Bean
    public Binding shippingRateRequestBinding() {
        return BindingBuilder.bind(shippingRateRequestQueue())
                .to(shippingExchange())
                .with(requestRoutingKey);
    }

    // ── Dead-letter exchange & queue ──────────────────────────────────────────

    @Bean
    public DirectExchange shippingDeadLetterExchange() {
        return ExchangeBuilder.directExchange(dlx).durable(true).build();
    }

    @Bean
    public Queue shippingDeadLetterQueue() {
        return QueueBuilder.durable(dlq).build();
    }

    @Bean
    public Binding shippingDeadLetterBinding() {
        return BindingBuilder.bind(shippingDeadLetterQueue())
                .to(shippingDeadLetterExchange())
                .with(dlqRoutingKey);
    }

    // ── Listener container factory ─────────────────────────────────────────────

    /**
     * Separate container factory from the backorder one — different prefetch and
     * concurrency settings. Each shipping message triggers 3+ HTTP calls, so a
     * lower prefetch (3 vs 5) prevents a single worker from holding too many
     * in-flight messages during carrier latency spikes.
     *
     * Uses the Spring Boot-autoconfigured ObjectMapper (which has JavaTimeModule
     * registered) to correctly handle LocalDate in ShipmentRequest.
     */
    @Bean
    public SimpleRabbitListenerContainerFactory shippingRateListenerContainerFactory(
            ConnectionFactory connectionFactory,
            ObjectMapper objectMapper) {

        MessageConverter converter = new Jackson2JsonMessageConverter(objectMapper);

        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(converter);
        factory.setConcurrentConsumers(minWorkers);
        factory.setMaxConcurrentConsumers(maxWorkers);
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        factory.setPrefetchCount(prefetch);
        return factory;
    }
}
