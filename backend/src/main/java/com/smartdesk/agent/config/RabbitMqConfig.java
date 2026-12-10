package com.smartdesk.agent.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 拓扑配置：知识库异步切片队列 + 死信队列 (DLQ)
 */
@Configuration
public class RabbitMqConfig {

    public static final String KB_EXCHANGE = "smartdesk.kb.exchange";
    public static final String KB_INGEST_QUEUE = "smartdesk.kb.ingest.queue";
    public static final String KB_INGEST_ROUTING_KEY = "kb.ingest";

    public static final String KB_DLX_EXCHANGE = "smartdesk.kb.dlx.exchange";
    public static final String KB_DLQ_QUEUE = "smartdesk.kb.ingest.dlq";
    public static final String KB_DLQ_ROUTING_KEY = "kb.ingest.dlq";

    @Bean
    public DirectExchange kbExchange() {
        return new DirectExchange(KB_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange kbDlxExchange() {
        return new DirectExchange(KB_DLX_EXCHANGE, true, false);
    }

    @Bean
    public Queue kbIngestQueue() {
        return QueueBuilder.durable(KB_INGEST_QUEUE)
                .withArgument("x-dead-letter-exchange", KB_DLX_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", KB_DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue kbIngestDlq() {
        return QueueBuilder.durable(KB_DLQ_QUEUE).build();
    }

    @Bean
    public Binding kbIngestBinding(Queue kbIngestQueue, DirectExchange kbExchange) {
        return BindingBuilder.bind(kbIngestQueue).to(kbExchange).with(KB_INGEST_ROUTING_KEY);
    }

    @Bean
    public Binding kbDlqBinding(Queue kbIngestDlq, DirectExchange kbDlxExchange) {
        return BindingBuilder.bind(kbIngestDlq).to(kbDlxExchange).with(KB_DLQ_ROUTING_KEY);
    }

    @Bean
    public MessageConverter jacksonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
