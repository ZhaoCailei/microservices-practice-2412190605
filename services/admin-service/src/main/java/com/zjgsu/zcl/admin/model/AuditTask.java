package com.zjgsu.zcl.admin.model;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * 消费失物发布事件后生成的待审核任务。
 *
 * <p>这是 admin-service 自己的读模型：lost-service 只需要发布“失物已发布”事实，
 * 不需要知道 admin-service 如何存审核待办。
 */
@Entity
@Table(name = "audit_tasks", uniqueConstraints = {
        @UniqueConstraint(name = "uk_audit_tasks_lost_item_id", columnNames = "lost_item_id"),
        @UniqueConstraint(name = "uk_audit_tasks_event_id", columnNames = "event_id")
})
public class AuditTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "lost_item_id", nullable = false)
    private Long lostItemId;

    @Column(nullable = false, length = 20)
    private String status;

    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getLostItemId() {
        return lostItemId;
    }

    public void setLostItemId(Long lostItemId) {
        this.lostItemId = lostItemId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getEventId() {
        return eventId;
    }

    public void setEventId(String eventId) {
        this.eventId = eventId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
