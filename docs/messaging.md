# 领域事件设计：失物发布后异步生成审核待办

## 1. 场景与目标

失物发布成功后，审核服务需要生成一条“待审核任务”。如果 `lost-service` 同步调用 `admin-service`：

- 发布接口会被审核服务的可用性拖累；
- 两个服务产生强耦合；
- 审核服务故障时，失物可能发布失败或超时。

因此选择领域事件异步解耦：

- **生产者**：`lost-service`
- **消费者**：`admin-service`
- **事件**：`LostItemPublishedEvent`
- **结果**：`admin-service` 收到事件后幂等创建待审核任务，`lost-service` 发布接口立即返回。

为什么适合异步：

1. “失物已发布”是一个已经发生的业务事实，不需要发布请求等待审核服务处理；
2. 审核待办生成允许延迟（秒级最终一致）；
3. 审核服务暂时不可用时，消息可以在队列中等待重试；
4. 发布流量高峰时，队列可以削峰。

## 2. 事件契约

| 项目 | 值 |
|---|---|
| 事件名称 | `LostItemPublishedEvent` |
| 生产者服务 | `lost-service` |
| 消费者服务 | `admin-service` |
| Exchange | `lostfound.lost-item.exchange`（topic，durable） |
| Queue | `lostfound.admin.audit-pending.queue`（durable） |
| Routing Key | `lost.item.published` |
| 死信交换机 | `lostfound.lost-item.dlx` |
| 死信队列 | `lostfound.admin.audit-pending.dlq` |
| 消息格式 | JSON，UTF-8，persistent |

队列命名没有使用 `test`，而是包含业务含义：

```text
lostfound.admin.audit-pending.queue
```

表示“失物招领系统、管理员侧、待审核任务队列”。

## 3. 消息流

```text
用户 POST /api/lost-items
        │
        ▼
lost-service 保存 lost_items
        │ 事务提交后
        ▼
publish LostItemPublishedEvent
        │ routing key = lost.item.published
        ▼
Exchange: lostfound.lost-item.exchange
        │
        ▼
Queue: lostfound.admin.audit-pending.queue
        │
        ▼
admin-service 消费
        │
        ├─ 成功：写入 audit_tasks，手动 ACK
        └─ 失败：重试；超过次数进入 DLQ
```

## 4. 消息 JSON 示例

```json
{
  "eventId": "9b7d0c1e-6a5f-4c2e-9a1d-3f8b7c6d5e4f",
  "eventType": "LostItemPublishedEvent",
  "eventVersion": "1.0",
  "occurredAt": "2026-12-04T06:30:00Z",
  "producer": "lost-service",
  "payload": {
    "lostItemId": 63,
    "itemName": "黑色折叠伞",
    "feature": "伞柄贴有蓝色标签",
    "userId": 1,
    "publishedAt": "2026-12-04T06:29:58Z"
  }
}
```

字段说明：

| 字段 | 说明 |
|---|---|
| `eventId` | 事件唯一 ID，用于消费端幂等 |
| `eventType` | 事件类型，固定为 `LostItemPublishedEvent` |
| `eventVersion` | 事件版本，便于后续演进 |
| `occurredAt` | 事件发生时间，ISO-8601 UTC |
| `producer` | 生产者服务名 |
| `payload.lostItemId` | 失物 ID，消费端幂等键 |
| `payload.userId` | 发布者用户 ID |
| `payload.itemName` / `feature` | 失物名称和特征 |

## 5. 可靠性设计

### 5.1 生产端

- 失物事务提交后再发送事件，避免“数据库回滚但消息已发出”；
- 开启 publisher confirm，确认消息到达 Exchange；
- 设置 `mandatory=true`，路由失败时能感知；
- 消息设置 `deliveryMode=2`（persistent）。

### 5.2 消费端

- 手动 ACK：业务处理成功后 ACK；
- 处理失败 `NACK` 并重试，超过重试次数进入死信队列；
- 幂等：以 `lostItemId` 唯一约束或 `eventId` 去重表防止重复消费；
- 记录日志：`eventId`、`lostItemId`、消费结果、异常堆栈。

### 5.3 队列

- Exchange、Queue 均声明 durable；
- 配置 DLX/DLQ；
- 监控队列积压和死信数量。

## 6. 消费端处理规则

`admin-service` 收到事件后：

1. 校验 `eventType`、`eventVersion`、`lostItemId`；
2. 按 `lostItemId` 查询是否已有待审核任务；
3. 已存在则直接 ACK（幂等）；
4. 不存在则插入待审核任务，状态为 `PENDING`；
5. 插入成功后 ACK；失败则重试或进入 DLQ。

待审核任务建议字段：

```text
audit_tasks:
  id
  lost_item_id  唯一
  status        PENDING / APPROVED / REJECTED
  event_id      唯一，用于去重
  created_at
```

## 7. 后续落地计划

本阶段按图二要求先完成事件设计，后续实践阶段再落地：

1. `compose.yaml` 增加 RabbitMQ 服务；
2. `lost-service` 增加 RabbitMQ 依赖、事件发布器和事务提交后发送逻辑；
3. `admin-service` 增加监听器、待审核任务表和幂等处理；
4. 增加发送/消费测试脚本和运行截图；
5. 验证：发布失物后，`audit_tasks` 自动出现一条待审核任务。
