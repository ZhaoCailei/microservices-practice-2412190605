package com.zjgsu.zcl.lost.messaging;

/**
 * 失物发布事件在 RabbitMQ 里的固定名称。
 *
 * <p>这些名称同时出现在生产者（lost-service）和消费者（admin-service）中，
 * 两边必须完全一致；生产者和消费者是独立部署的，不共享 Java 类。
 */
public final class RabbitMqConstants {

    /** 业务事件交换机：topic 类型，按 routing key 路由 */
    public static final String EXCHANGE = "lostfound.lost-item.exchange";

    /** 待审核任务队列：admin-service 消费 */
    public static final String QUEUE = "lostfound.admin.audit-pending.queue";

    /** 失物发布事件的路由键 */
    public static final String ROUTING_KEY = "lost.item.published";

    /** 死信交换机：消费失败的消息转到这里 */
    public static final String DEAD_LETTER_EXCHANGE = "lostfound.lost-item.dlx";

    /** 死信队列：保留失败消息，便于排查和重放 */
    public static final String DEAD_LETTER_QUEUE = "lostfound.admin.audit-pending.dlq";

    /** 死信路由键 */
    public static final String DEAD_LETTER_ROUTING_KEY = "lost.item.published.dlq";

    private RabbitMqConstants() {
    }
}
