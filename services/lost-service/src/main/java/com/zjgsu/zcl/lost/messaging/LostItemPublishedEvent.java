package com.zjgsu.zcl.lost.messaging;

import java.time.Instant;

/**
 * 失物发布领域事件的 JSON 契约。
 *
 * <p>生产者和消费者各自有一份相同的 DTO：微服务不共享实体类，
 * 只通过 JSON 字段名和含义约定契约，避免服务间编译期耦合。
 */
public record LostItemPublishedEvent(
        String eventId,
        String eventType,
        String eventVersion,
        Instant occurredAt,
        String producer,
        Payload payload
) {

    public static final String TYPE = "LostItemPublishedEvent";
    public static final String VERSION = "1.0";

    public record Payload(
            Long lostItemId,
            String itemName,
            String feature,
            Long userId,
            Instant publishedAt
    ) {
    }
}
