package com.zjgsu.zcl.admin.messaging;

import java.time.Instant;

/**
 * 消费端的事件 DTO：字段与生产端一致，但类名/包名独立。
 *
 * <p>这就是微服务之间“通过消息契约解耦”的体现：消费者不依赖生产者的 jar。
 */
public record LostItemPublishedEvent(
        String eventId,
        String eventType,
        String eventVersion,
        Instant occurredAt,
        String producer,
        Payload payload
) {

    public record Payload(
            Long lostItemId,
            String itemName,
            String feature,
            Long userId,
            Instant publishedAt
    ) {
    }
}
