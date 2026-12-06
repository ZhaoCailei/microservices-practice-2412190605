package com.zjgsu.zcl.admin.messaging;

/**
 * 与 lost-service 生产端完全一致的 RabbitMQ 名称。
 *
 * <p>消费者和生产者是独立工程，不能共享类，所以这里复制同一组常量；
 * 修改时必须两边同步，或者后续抽成公共契约模块。
 */
public final class RabbitMqConstants {

    public static final String EXCHANGE = "lostfound.lost-item.exchange";
    public static final String QUEUE = "lostfound.admin.audit-pending.queue";
    public static final String ROUTING_KEY = "lost.item.published";
    public static final String DEAD_LETTER_EXCHANGE = "lostfound.lost-item.dlx";
    public static final String DEAD_LETTER_QUEUE = "lostfound.admin.audit-pending.dlq";
    public static final String DEAD_LETTER_ROUTING_KEY = "lost.item.published.dlq";

    private RabbitMqConstants() {
    }
}
