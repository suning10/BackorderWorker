package com.example.backorder.config;

import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Declares the full RabbitMQ topology:
 *
 *  [Producer]
 *      │  routing-key: inventory.restocked
 *      ▼
 *  backorder.exchange  (direct)
 *      │
 *      ▼
 *  backorder.work.queue  ──(on rejection/expiry)──▶  backorder.dlx  ──▶  backorder.dead.queue
 *
 * Dead-letter queue holds messages that failed max-attempts retries.
 * Ops can inspect / replay from backorder.dead.queue manually.
 */
@Configuration
public class RabbitMqConfig {

    @Value("${app.rabbitmq.exchange}")        private String exchange;
    @Value("${app.rabbitmq.queue}")           private String queue;
    @Value("${app.rabbitmq.routing-key}")     private String routingKey;
    @Value("${app.rabbitmq.dlx}")             private String dlx;
    @Value("${app.rabbitmq.dlq}")             private String dlq;
    @Value("${app.rabbitmq.dlq-routing-key}") private String dlqRoutingKey;
    @Value("${app.rabbitmq.min-workers}")     private int minWorkers;
    @Value("${app.rabbitmq.max-workers}")     private int maxWorkers;

    // ── Main exchange & queue ──────────────────────────────────────────────

    @Bean
    public DirectExchange backorderExchange() {
        return ExchangeBuilder.directExchange(exchange).durable(true).build();
    }

    @Bean
    public Queue backorderWorkQueue() {
        return QueueBuilder.durable(queue)
                // Route rejected/expired messages to the DLX
                .withArgument("x-dead-letter-exchange", dlx)
                .withArgument("x-dead-letter-routing-key", dlqRoutingKey)
                .build();
    }

    @Bean
    public Binding backorderBinding() {
        return BindingBuilder.bind(backorderWorkQueue())
                .to(backorderExchange())
                .with(routingKey);
    }

    // ── Dead-letter exchange & queue ──────────────────────────────────────

    @Bean
    public DirectExchange deadLetterExchange() {
        return ExchangeBuilder.directExchange(dlx).durable(true).build();
    }

    @Bean
    public Queue deadLetterQueue() {
        return QueueBuilder.durable(dlq).build();
    }

    @Bean
    public Binding deadLetterBinding() {
        return BindingBuilder.bind(deadLetterQueue())
                .to(deadLetterExchange())
                .with(dlqRoutingKey);
    }

    // ── Serialization ─────────────────────────────────────────────────────

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(jsonMessageConverter());
        return template;
    }

    // ── Listener container — controls worker concurrency ──────────────────

    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory) {

        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(jsonMessageConverter());
        factory.setConcurrentConsumers(minWorkers);    // start with min workers
        factory.setMaxConcurrentConsumers(maxWorkers); // scale up to max on demand
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        factory.setPrefetchCount(5);
        return factory;
    }
}
