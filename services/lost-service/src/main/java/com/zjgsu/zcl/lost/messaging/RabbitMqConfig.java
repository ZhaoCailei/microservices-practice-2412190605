package com.zjgsu.zcl.lost.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.JacksonJavaTypeMapper;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * 生产端 RabbitMQ 配置：声明交换机/队列、JSON 消息转换器、带确认回调的 RabbitTemplate。
 */
@Configuration
public class RabbitMqConfig {

    private static final Logger log = LoggerFactory.getLogger(RabbitMqConfig.class);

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

    //保存失败消息，方便排查和重放。
    @Bean
    public Queue lostItemDeadLetterQueue() {
        return QueueBuilder.durable(RabbitMqConstants.DEAD_LETTER_QUEUE).build();
    }

    // @Qualifier 的作用：容器里有两个 Queue Bean 和两个 TopicExchange Bean，按类型注入会产生歧义，所以用 Bean 名称明确指定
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

    /**
     * 用 Spring Boot 的 JsonMapper 序列化事件。
     *
     * <p>消费者方法参数已经声明了具体 DTO 类型，所以优先使用“方法签名推断类型”，
     * 不依赖生产者的 Java 类名，避免两个服务包名不同导致反序列化失败。
     */
    //JSON 消息转换器，让 RabbitMQ 消息在 Java 对象和 JSON 之间自动转换。
    @Bean
    public JacksonJsonMessageConverter jacksonJsonMessageConverter(JsonMapper jsonMapper) {
        JacksonJsonMessageConverter converter = new JacksonJsonMessageConverter(jsonMapper);
        converter.setTypePrecedence(JacksonJavaTypeMapper.TypePrecedence.INFERRED);
        converter.setAlwaysConvertToInferredType(true);
        return converter;
    }

    /**
     * 显式配置 RabbitTemplate：JSON 转换、mandatory、发布确认和路由失败日志。
     */
    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory,
                                         JacksonJsonMessageConverter converter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        //mandatory 的作用是：如果消息到达 Exchange 后找不到匹配的队列，RabbitMQ 会把消息退回给生产者，而不是直接丢弃
        template.setMessageConverter(converter);

        template.setMandatory(true);

        //回调在 RabbitMQ 返回确认结果时触发。
        template.setConfirmCallback((correlation, ack, cause) -> {
            if (!ack) {
                log.error("RabbitMQ 未确认消息: correlation={}, cause={}", correlation, cause);
            }
        });
        //这个回调在消息无法路由到队列、被 RabbitMQ 退回时触发。
        template.setReturnsCallback(returned -> log.error(
                "消息未路由到队列: exchange={}, routingKey={}, replyText={}",
                returned.getExchange(), returned.getRoutingKey(), returned.getReplyText()));

        return template;
    }
}
