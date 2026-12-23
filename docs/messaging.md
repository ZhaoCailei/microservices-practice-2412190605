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
        ├─ 成功：写入 audit_tasks，容器自动 ACK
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

- ACK：配置为 `acknowledge-mode: auto`；业务方法正常返回后由 Spring AMQP 容器自动确认，业务代码不手动调用 `basicAck`；异常抛出后由容器重试；
- 处理失败记录日志并重试，超过重试次数进入死信队列；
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
3. 已存在则直接返回，由容器自动 ACK（幂等）；
4. 不存在则插入待审核任务，状态为 `PENDING`；
5. 插入成功后正常返回，由容器自动 ACK；失败则重试或进入 DLQ。

待审核任务建议字段：

```text
audit_tasks:
  id
  lost_item_id  唯一
  status        PENDING / APPROVED / REJECTED
  event_id      唯一，用于去重
  created_at
```

## 7. 落地实现（RabbitMQ 集成）

本设计已在仓库中落地，核心文件如下：

| 层 | 文件 | 作用 |
|---|---|---|
| Compose | `compose.yaml` 的 `rabbitmq` 服务 | `rabbitmq:4.3.6-management`，5672 与 15672 |
| 生产端 | `services/lost-service/.../messaging/LostItemEventPublisher.java` | 事务提交后发送事件 |
| 生产端 | `services/lost-service/.../messaging/RabbitMqConfig.java` | 声明 Exchange/Queue、JSON 转换、发布确认 |
| 消费端 | `services/admin-service/.../messaging/LostItemPublishedEventConsumer.java` | 监听队列、幂等创建待审核任务 |
| 消费端 | `services/admin-service/.../model/AuditTask.java` | `audit_tasks` 表，状态 `PENDING` |
| 验证 | `scripts/rabbitmq-test.sh` | 正常消费 + 非法事件进入 DLQ 的端到端验证 |

### 7.1 生产端

- `LostItemService` 在 `entityManager.persist(item)` 后调用 `publishAfterCommit`；
- 使用 `TransactionSynchronizationManager` 在事务提交后才发送；
- 发送前构造 `LostItemPublishedEvent`，字段与本文第 4 节一致；
- `RabbitTemplate` 开启 `mandatory`，并注册 confirm/return 回调，发送失败写错误日志。

### 7.2 消费端

- `@RabbitListener(queues = "lostfound.admin.audit-pending.queue")` 接收事件；
- 校验 `eventId`、`payload.lostItemId`，字段不完整时抛出 `AmqpRejectAndDontRequeueException`；
- 按 `eventId`、`lostItemId` 做幂等判断；
- 成功时插入 `audit_tasks`，状态 `PENDING`；容器按自动 ACK 模式确认消息；
- 数据库异常记录日志并抛出，由 Spring Retry 重试，重试 3 次后进入 DLQ。

### 7.3 失败处理

- 消费端配置 `spring.rabbitmq.listener.simple.retry`：首次失败后最多重试 3 次，退避重试；
- 队列绑定死信交换机 `lostfound.lost-item.dlx` 和死信队列 `lostfound.admin.audit-pending.dlq`；
- 非法事件不会无限重入主队列，经过重试后被拒绝并进入死信队列；
- 生产端发送失败只记录日志，不回滚已提交的失物数据。
