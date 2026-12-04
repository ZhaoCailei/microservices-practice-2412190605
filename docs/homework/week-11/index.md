# 第十一周作业

## 1. 设计领域事件

### 1.1 场景选择

选择“失物发布后异步生成审核待办”作为跨服务异步流程：

- 生产者：`lost-service`
- 消费者：`admin-service`
- 事件：`LostItemPublishedEvent`
- 目的：失物发布成功后，审核服务异步生成待审核任务，发布接口不依赖审核服务的实时可用性。

选择理由：发布失物与生成审核待办不需要强一致；审核服务短暂不可用时，消息可留在队列中重试，适合用领域事件解耦。

### 1.2 事件设计

| 项目 | 值 |
|---|---|
| 事件名称 | `LostItemPublishedEvent` |
| 生产者服务 | `lost-service` |
| 消费者服务 | `admin-service` |
| Exchange | `lostfound.lost-item.exchange` |
| Queue | `lostfound.admin.audit-pending.queue` |
| Routing Key | `lost.item.published` |
| 消息格式 | JSON，persistent |

完整设计、字段说明和消息 JSON 示例见：

[领域事件设计](../../messaging.md)

消息 JSON 示例：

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

### 1.3 实现思路

1. `lost-service` 在失物保存事务提交后发布事件，避免事务回滚但消息已发出；
2. 消息通过 topic Exchange 按 `lost.item.published` 路由到待审核队列；
3. `admin-service` 消费后按 `lostItemId` 幂等创建待审核任务；
4. 消费成功手动 ACK；失败重试，超过次数进入死信队列；
5. 发布端开启 publisher confirm，消息持久化，保证可追踪。

本阶段按图二要求完成“设计领域事件”，RabbitMQ 集成与生产/消费代码在后续实践阶段落地。

### 1.4 运行命令与结果

本阶段实际执行的是文档完整性校验：

```powershell
Select-String -Path docs\messaging.md -Pattern '事件名称|生产者服务|消费者服务|Exchange|Queue|Routing Key|消息 JSON'
```

执行结果：

```text
docs\messaging.md:29:| 事件名称 | `LostItemPublishedEvent` |
docs\messaging.md:30:| 生产者服务 | `lost-service` |
docs\messaging.md:31:| 消费者服务 | `admin-service` |
docs\messaging.md:32:| Exchange | `lostfound.lost-item.exchange`（topic，durable） |
docs\messaging.md:33:| Queue | `lostfound.admin.audit-pending.queue`（durable） |
docs\messaging.md:34:| Routing Key | `lost.item.published` |
docs\messaging.md:71:## 4. 消息 JSON 示例
```

校验项：

- 事件名称：已写明 `LostItemPublishedEvent`；
- 生产者服务：`lost-service`；
- 消费者服务：`admin-service`；
- Exchange：`lostfound.lost-item.exchange`；
- Queue：`lostfound.admin.audit-pending.queue`；
- Routing Key：`lost.item.published`；
- 消息 JSON 示例：已给出完整字段。

截图见：

<!-- 截图放到 screenshots/ 后，取消下面一行的注释 -->
<!-- ![领域事件设计](screenshots/01-messaging-design.png) -->
