package com.zjgsu.zcl.lost.service;

import com.zjgsu.zcl.lost.client.UserClient;
import com.zjgsu.zcl.lost.messaging.LostItemEventPublisher;
import com.zjgsu.zcl.lost.model.LostItem;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

@Service
public class LostItemService {

    private final UserClient userClient;
    private final LostItemEventPublisher eventPublisher;

    @PersistenceContext
    private EntityManager entityManager;

    public LostItemService(UserClient userClient, LostItemEventPublisher eventPublisher) {
        this.userClient = userClient;
        this.eventPublisher = eventPublisher;
    }

    @Transactional
    public LostItem createLostItem(LostItem item) {
        // 严格校验：如果依赖服务不可用或用户不存在，直接抛异常中断，不写库
        if (!userClient.checkUserExists(item.getUserId())) {
            throw new IllegalArgumentException(
                    "发布失败：用户 " + item.getUserId() + " 不存在，无法发布失物");
        }

        entityManager.persist(item);
        // 事务提交后发送领域事件；发送失败记录日志，不影响已落库的失物
        eventPublisher.publishAfterCommit(item);
        return item;
    }
}