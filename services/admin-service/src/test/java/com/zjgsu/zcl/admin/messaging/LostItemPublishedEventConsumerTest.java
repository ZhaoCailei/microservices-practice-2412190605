package com.zjgsu.zcl.admin.messaging;

import com.zjgsu.zcl.admin.model.AuditTask;
import com.zjgsu.zcl.admin.repository.AuditTaskRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 消费者单元测试：不连接 RabbitMQ，只验证消息处理规则。
 */
@ExtendWith(MockitoExtension.class)
class LostItemPublishedEventConsumerTest {

    @Mock
    private AuditTaskRepository auditTaskRepository;

    @InjectMocks
    private LostItemPublishedEventConsumer consumer;

    @Test
    void onMessage_shouldCreatePendingAuditTask() {
        LostItemPublishedEvent event = event(63L, "event-1");

        consumer.onMessage(event);

        ArgumentCaptor<AuditTask> captor = ArgumentCaptor.forClass(AuditTask.class);
        verify(auditTaskRepository).save(captor.capture());

        AuditTask task = captor.getValue();
        assertEquals(63L, task.getLostItemId());
        assertEquals("event-1", task.getEventId());
        assertEquals("PENDING", task.getStatus());
        assertNotNull(task.getCreatedAt());
    }

    @Test
    void onMessage_shouldIgnoreDuplicateEvent() {
        when(auditTaskRepository.existsByEventId("event-1")).thenReturn(true);

        consumer.onMessage(event(63L, "event-1"));

        verify(auditTaskRepository, never()).save(any());
    }

    @Test
    void onMessage_shouldIgnoreSameLostItemEvenWithDifferentEventId() {
        when(auditTaskRepository.existsByLostItemId(63L)).thenReturn(true);

        consumer.onMessage(event(63L, "event-2"));

        verify(auditTaskRepository, never()).save(any());
    }

    @Test
    void onMessage_shouldRejectEventWithoutPayload() {
        LostItemPublishedEvent invalid = new LostItemPublishedEvent(
                "bad-event", "LostItemPublishedEvent", "1.0", Instant.now(), "lost-service", null);

        assertThrows(AmqpRejectAndDontRequeueException.class, () -> consumer.onMessage(invalid));
        verify(auditTaskRepository, never()).save(any());
    }

    private LostItemPublishedEvent event(Long lostItemId, String eventId) {
        return new LostItemPublishedEvent(
                eventId,
                "LostItemPublishedEvent",
                "1.0",
                Instant.now(),
                "lost-service",
                new LostItemPublishedEvent.Payload(
                        lostItemId, "测试失物", "测试特征", 1L, Instant.now())
        );
    }
}
