package com.zjgsu.zcl.lost.messaging;

import com.zjgsu.zcl.lost.model.LostItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.UUID;

/**
 * 失物发布事件的生产者。
 *
 * <p>关键点：事件在数据库事务提交之后才发送，避免“事务回滚但消息已经发出去”。
 * 发送失败时只记录错误日志，不回滚已提交的失物数据，后续可通过补偿/重发处理。
 */
@Component
public class LostItemEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(LostItemEventPublisher.class);

    private final RabbitTemplate rabbitTemplate;

    public LostItemEventPublisher(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    /**
     * 在事务提交后发布事件；没有事务时直接发送，便于单元测试或非事务调用。
     */
    public void publishAfterCommit(LostItem item) {
        if (item == null || item.getId() == null) {
            log.warn("跳过失物发布事件：失物或 ID 为空");
            return;
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send(item);
                }
            });
        } else {
            send(item);
        }
    }

    private void send(LostItem item) {
        LostItemPublishedEvent event = new LostItemPublishedEvent(
                UUID.randomUUID().toString(),
                LostItemPublishedEvent.TYPE,
                LostItemPublishedEvent.VERSION,
                Instant.now(),
                "lost-service",
                new LostItemPublishedEvent.Payload(
                        item.getId(),
                        item.getItemName(),
                        item.getFeature(),
                        item.getUserId(),
                        Instant.now()
                )
        );

        try {
            rabbitTemplate.convertAndSend(RabbitMqConstants.EXCHANGE, RabbitMqConstants.ROUTING_KEY, event);
            log.info("发送失物发布事件成功: eventId={}, lostItemId={}, exchange={}, routingKey={}",
                    event.eventId(), item.getId(), RabbitMqConstants.EXCHANGE, RabbitMqConstants.ROUTING_KEY);
        } catch (AmqpException e) {
            log.error("发送失物发布事件失败: eventId={}, lostItemId={}",
                    event.eventId(), item.getId(), e);
        }
    }
}
