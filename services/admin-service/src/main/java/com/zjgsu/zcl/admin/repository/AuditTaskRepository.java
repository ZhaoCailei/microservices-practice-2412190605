package com.zjgsu.zcl.admin.repository;

import com.zjgsu.zcl.admin.model.AuditTask;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/**
 * 待审核任务数据访问层。
 */
public interface AuditTaskRepository extends JpaRepository<AuditTask, Long> {

    /** 事件 ID 去重：同一条消息重复投递时不再生成任务 */
    boolean existsByEventId(String eventId);

    /** 失物 ID 唯一：一条失物只生成一条待审核任务 */
    boolean existsByLostItemId(Long lostItemId);

    Optional<AuditTask> findByLostItemId(Long lostItemId);
}
