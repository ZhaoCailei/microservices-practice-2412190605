package com.zjgsu.zcl.admin.messaging;

import com.zjgsu.zcl.admin.model.AuditTask;
import com.zjgsu.zcl.admin.repository.AuditTaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * 失物发布事件消费者。
 *
 * <p>处理规则：
 * <ol>
 *   <li>字段不完整：记录错误并拒绝，不无限重入队列；</li>
 *   <li>重复事件：按 eventId / lostItemId 幂等跳过；</li>
 *   <li>正常事件：插入 PENDING 待审核任务；</li>
 *   <li>数据库异常：记录日志并抛出，交给容器重试/死信处理。</li>
 * </ol>
 */
@Component
public class LostItemPublishedEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(LostItemPublishedEventConsumer.class);

    private final AuditTaskRepository auditTaskRepository;

    public LostItemPublishedEventConsumer(AuditTaskRepository auditTaskRepository) {
        this.auditTaskRepository = auditTaskRepository;
    }

    @RabbitListener(queues = RabbitMqConstants.QUEUE)
    public void onMessage(LostItemPublishedEvent event) {
        if (event == null || event.eventId() == null || event.payload() == null
                || event.payload().lostItemId() == null) {
            log.error("收到非法失物发布事件（INVALID_EVENT），拒绝处理: {}", event);
            throw new AmqpRejectAndDontRequeueException("失物发布事件字段不完整");
        }

        Long lostItemId = event.payload().lostItemId();

        // 幂等：同一事件重复投递、或同一失物已生成过任务，直接确认
        if (auditTaskRepository.existsByEventId(event.eventId())
                || auditTaskRepository.existsByLostItemId(lostItemId)) {
            log.info("重复的失物发布事件，已忽略: eventId={}, lostItemId={}", event.eventId(), lostItemId);
            return;
        }

        try {
            AuditTask task = new AuditTask();
            task.setLostItemId(lostItemId);
            task.setEventId(event.eventId());
            task.setStatus("PENDING");
            task.setCreatedAt(Instant.now());
            auditTaskRepository.save(task);

            log.info("消费失物发布事件成功: eventId={}, lostItemId={}, auditTaskId={}, status=PENDING",
                    event.eventId(), lostItemId, task.getId());
        } catch (DataIntegrityViolationException e) {
            // 并发重复投递时唯一约束会兜底，视为幂等成功，避免无意义重试
            log.warn("失物发布事件重复（唯一约束已存在）: eventId={}, lostItemId={}",
                    event.eventId(), lostItemId);
        } catch (Exception e) {
            // 交给 Spring Retry 重试；超过次数后由容器拒绝并进入死信队列
            log.error("消费失物发布事件失败: eventId={}, lostItemId={}", event.eventId(), lostItemId, e);
            throw e;
        }
    }
}
