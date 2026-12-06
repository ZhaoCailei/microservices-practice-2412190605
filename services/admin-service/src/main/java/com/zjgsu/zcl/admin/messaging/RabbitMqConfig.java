package com.zjgsu.zcl.admin.messaging;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.JacksonJavaTypeMapper;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.amqp.autoconfigure.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * 消费端 RabbitMQ 配置：声明同一组交换机/队列，并让监听容器使用 JSON 转换器。
 */
@Configuration
public class RabbitMqConfig {

    @Bean
    public TopicExchange lostItemExchange() {
        return new TopicExchange(RabbitMqConstants.EXCHANGE, true, false);
    }

    @Bean
    public Queue lostItemPublishedQueue() {
        return QueueBuilder.durable(RabbitMqConstants.QUEUE)
                .deadLetterExchange(RabbitMqConstants.DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(RabbitMqConstants.DEAD_LETTER_ROUTING_KEY)
                .build();
    }

    @Bean
    public TopicExchange lostItemDeadLetterExchange() {
        return new TopicExchange(RabbitMqConstants.DEAD_LETTER_EXCHANGE, true, false);
    }

    @Bean
    public Queue lostItemDeadLetterQueue() {
        return QueueBuilder.durable(RabbitMqConstants.DEAD_LETTER_QUEUE).build();
    }

    @Bean
    public Binding lostItemPublishedBinding(
            @Qualifier("lostItemPublishedQueue") Queue queue,
            @Qualifier("lostItemExchange") TopicExchange exchange) {
        return BindingBuilder.bind(queue).to(exchange).with(RabbitMqConstants.ROUTING_KEY);
    }

    @Bean
    public Binding lostItemDeadLetterBinding(
            @Qualifier("lostItemDeadLetterQueue") Queue queue,
            @Qualifier("lostItemDeadLetterExchange") TopicExchange exchange) {
        return BindingBuilder.bind(queue).to(exchange).with(RabbitMqConstants.DEAD_LETTER_ROUTING_KEY);
    }

    @Bean
    public JacksonJsonMessageConverter jacksonJsonMessageConverter(JsonMapper jsonMapper) {
        JacksonJsonMessageConverter converter = new JacksonJsonMessageConverter(jsonMapper);
        converter.setTypePrecedence(JacksonJavaTypeMapper.TypePrecedence.INFERRED);
        converter.setAlwaysConvertToInferredType(true);
        return converter;
    }

    /**
     * 监听容器显式使用 JSON 转换器；同时保留 Boot 配置里的 ACK、重试、并发等参数。
     */
    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer,
            ConnectionFactory connectionFactory,
            JacksonJsonMessageConverter converter) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setMessageConverter(converter);
        return factory;
    }
}
