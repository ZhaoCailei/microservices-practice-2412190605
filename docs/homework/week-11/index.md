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
4. 消费端配置 `acknowledge-mode: auto`：监听方法正常返回后由 Spring AMQP 容器自动 ACK，业务代码不手动调用 `basicAck`；抛出异常时按 `retry` 配置重试，超过次数后拒绝并进入死信队列；
5. 发布端开启 publisher confirm，消息持久化，保证可追踪。

RabbitMQ 集成与生产/消费代码已在本页第 2 节落地。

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

## 2. 集成 RabbitMQ

### 2.1 完成结果

- `compose.yaml` 增加 `rabbitmq:4.3.6-management`，只绑定宿主机回环地址：
  - `127.0.0.1:5672`：服务连接；
  - `127.0.0.1:15672`：管理控制台。
- `lost-service` 在失物事务提交后发送 `LostItemPublishedEvent`；
- `admin-service` 监听 `lostfound.admin.audit-pending.queue`，幂等创建 `audit_tasks` 的 `PENDING` 任务；
- 消费失败有重试配置和错误日志，非法事件进入死信队列；
- 新增 `scripts/rabbitmq-test.sh`，可重复触发一次完整的发送和消费。

### 2.2 实现思路

```text
POST /api/lost-items
        │
        ▼
lost-service 保存失物
        │ 事务提交后
        ▼
RabbitTemplate 发送 JSON 事件
        │ exchange: lostfound.lost-item.exchange
        │ routing key: lost.item.published
        ▼
queue: lostfound.admin.audit-pending.queue
        │
        ▼
admin-service @RabbitListener
        │
        ├─ 正常：插入 audit_tasks（PENDING）
        ├─ 重复：按 eventId / lostItemId 幂等跳过
        └─ 异常：记录日志 + 重试；非法事件进入 DLQ
```

关键实现：

1. `LostItemService` 调用 `LostItemEventPublisher.publishAfterCommit`；
2. 发布器用 `TransactionSynchronizationManager` 注册 `afterCommit` 回调，避免事务回滚后消息已发出；
3. `RabbitTemplate` 使用 JSON 转换器，开启 `mandatory`、publisher confirm 和 return 回调；
4. 消费端使用 `@RabbitListener`，数据库异常抛出后由 `spring.rabbitmq.listener.simple.retry` 重试；
5. 队列配置死信交换机 `lostfound.lost-item.dlx` 和死信队列 `lostfound.admin.audit-pending.dlq`。

### 2.3 运行命令

在仓库根目录执行：

```powershell
docker compose up -d --build rabbitmq lost-service admin-service
```

等待健康：

```powershell
docker compose ps rabbitmq lost-service admin-service
```

运行验证脚本（Git Bash）：

```bash
bash scripts/rabbitmq-test.sh
```

也可以看日志：

```powershell
docker compose logs --tail=50 lost-service
docker compose logs --tail=50 admin-service
```

RabbitMQ 管理台：

```text
http://localhost:15672
用户：lostfound
密码：lostfound_pwd（如果 .env 覆盖了 RABBITMQ_USER/PASSWORD，以 .env 为准）
```

查待审核任务：

```powershell
docker compose exec -T admin-db mysql -uadmin_app -padmin_app_pwd --default-character-set=utf8mb4 admin_db -e "select id,lost_item_id,status,event_id,created_at from audit_tasks order by id desc limit 5"
```

> 如果 `.env` 覆盖了 `ADMIN_DB_USER` / `ADMIN_DB_PASSWORD`，命令里的账号密码要同步替换。

### 2.4 运行结果

执行：

```bash
bash scripts/rabbitmq-test.sh
```

实际输出：

```text
============================================================
 RabbitMQ 集成验证：失物发布 → 审核待办
============================================================
1. 环境检查
  [PASS] RabbitMQ 管理端可访问（http://localhost:15672，用户 lostfound）
  [PASS] lost-service 健康接口正常（http://localhost:8082）
  [PASS] admin-service 健康接口正常（http://localhost:8083）
  [PASS] 业务队列已声明：lostfound.admin.audit-pending.queue
2. 正常发布：生产事件 → 消费事件 → 生成待审核任务
  发布前 audit_tasks 行数: 0
  [PASS] 失物发布成功（HTTP 200，失物 ID=64）
  [PASS] admin-service 已消费并创建待审核任务（PENDING，eventId=679d4316-9e19-4bb9-bda4-22aebfd52bfb）
  [PASS] admin-service 日志包含消费记录（lostItemId=64）
  [PASS] lost-service 日志包含发送记录（lostItemId=64）
3. 异常事件：消费者报错并进入死信队列
  发送前死信队列消息数: 0
  [PASS] 非法事件已路由到业务交换机
  [PASS] 非法事件进入死信队列（0 → 1）
  [PASS] admin-service 已记录非法事件错误日志（INVALID_EVENT）
============================================================
结果：PASS=11  FAIL=0
============================================================
```

数据库结果：

```text
id  lost_item_id  status   event_id                              created_at
1   64            PENDING  679d4316-9e19-4bb9-bda4-22aebfd52bfb  2026-12-04 08:05:03.153499
```

RabbitMQ 队列状态：

```text
name                                      messages  consumers
lostfound.admin.audit-pending.queue       0         1
lostfound.admin.audit-pending.dlq         1         0
```

消费端日志（节选）：

```text
消费失物发布事件成功: eventId=679d4316-9e19-4bb9-bda4-22aebfd52bfb, lostItemId=64, auditTaskId=1, status=PENDING
收到非法失物发布事件（INVALID_EVENT），拒绝处理: LostItemPublishedEvent[eventId=null, ...]
```

结论：正常事件被消费为 `PENDING` 待审核任务；非法事件重试后进入死信队列，验证了生产、消费和失败处理链路。

### 2.5 截图

截图统一放到 `docs/homework/week-11/screenshots/`，当前已保存：

```text
rabbitmq-queues.png       # RabbitMQ 队列消息数、消费者数（命令行）
consumer-audit-task.png   # audit_tasks 异步生成的 PENDING 记录
dlq.png                   # 死信队列消息数
rabbitmq-test-pass.png    # 测试脚本 PASS 输出
message-test-pass.png     # bash scripts/message-test.sh 的 PASS 输出（待补）
```

建议再补一张 RabbitMQ **管理界面 Queues and Streams** 页面截图，以及一张同时包含 lost-service 发送日志和 admin-service 消费日志的截图。

当前已保存的截图：

![RabbitMQ 队列](screenshots/rabbitmq-queues.png)
![异步审核任务](screenshots/consumer-audit-task.png)
![死信队列](screenshots/dlq.png)
![测试脚本结果](screenshots/rabbitmq-test-pass.png)

## 3. 可观察证据

本小题要求至少提供两项证据，这里记录三项：RabbitMQ 管理界面队列、服务日志、API 调用后的异步结果。

### 3.1 证据一：RabbitMQ 管理界面队列

打开 `http://localhost:15672`，进入 **Queues and Streams**，可以看到：

- `lostfound.admin.audit-pending.queue`：业务队列，消费者数为 1；
- `lostfound.admin.audit-pending.dlq`：死信队列，保留非法事件。

也可以用命令查看：

```powershell
docker compose exec -T rabbitmq rabbitmqctl -q list_queues name messages consumers
```

实际输出：

```text
name                                      messages  consumers
lostfound.admin.audit-pending.queue       0         1
lostfound.admin.audit-pending.dlq         1         0
```

对应截图：`rabbitmq-queues.png`。这张目前是命令行输出，若老师要求严格，建议再截一张管理界面 **Queues and Streams** 页面。

### 3.2 证据二：服务日志中的发送和消费

发送日志：

```powershell
docker compose logs --tail=200 lost-service 2>&1 | Select-String "发送失物发布事件|lostItemId="
```

实际输出：

```text
发送失物发布事件成功: eventId=679d4316-9e19-4bb9-bda4-22aebfd52bfb, lostItemId=64, exchange=lostfound.lost-item.exchange, routingKey=lost.item.published
```

消费日志：

```powershell
docker compose logs --tail=200 admin-service 2>&1 | Select-String "消费失物发布事件|INVALID_EVENT"
```

实际输出：

```text
消费失物发布事件成功: eventId=679d4316-9e19-4bb9-bda4-22aebfd52bfb, lostItemId=64, auditTaskId=1, status=PENDING
收到非法失物发布事件（INVALID_EVENT），拒绝处理: LostItemPublishedEvent[eventId=null, ...]
```

对应截图：建议补一张 `producer-consumer-log.png`，把上面的发送和消费两段日志放在同一张图里；`rabbitmq-test-pass.png` 中也包含日志检查通过项。

### 3.3 证据三：API 调用后的异步结果

调用失物发布接口后，同步响应只返回失物 ID；`admin-service` 在约 1 秒后异步写入审核任务。

```text
POST /api/lost-items
→ HTTP 200，失物 ID=64

lost-service  08:05:02.456  发送失物发布事件成功，lostItemId=64
admin-service 08:05:03.259  消费成功，auditTaskId=1，status=PENDING
```

查询 `audit_tasks`：

```powershell
docker compose exec -T admin-db mysql -uadmin_app -padmin_app_pwd --default-character-set=utf8mb4 admin_db -e "select id,lost_item_id,status,event_id,created_at from audit_tasks order by id desc limit 5"
```

实际结果：

```text
id  lost_item_id  status   event_id                              created_at
1   64            PENDING  679d4316-9e19-4bb9-bda4-22aebfd52bfb  2026-12-04 08:05:03.153499
```

对应截图：`consumer-audit-task.png`；完整自动化验证见 `rabbitmq-test-pass.png`。

### 3.4 复现方法

```powershell
docker compose up -d --build rabbitmq lost-service admin-service
```

```bash
bash scripts/rabbitmq-test.sh
```

脚本会依次检查 RabbitMQ、两个服务、业务队列、正常消费、`audit_tasks` 记录、发送/消费日志和死信队列，最终输出 `PASS=11  FAIL=0`。

## 4. 测试

本小题提供单元测试和端到端脚本两层验证。

实现思路：单元测试用 Mockito 隔离数据库，验证消费者在正常、重复和非法事件下的分支；端到端脚本连接真实 RabbitMQ/MySQL，通过 HTTP 发布失物并轮询 `audit_tasks`，再向交换机发送非法事件验证重试和死信队列。

### 4.1 消息相关单元测试

测试类：

`services/admin-service/src/test/java/com/zjgsu/zcl/admin/messaging/LostItemPublishedEventConsumerTest.java`

覆盖 4 个场景：

1. 正常事件：创建 `PENDING` 审核任务；
2. 重复 `eventId`：幂等跳过，不重复插入；
3. 重复 `lostItemId`：幂等跳过；
4. 非法事件：字段缺失时拒绝处理。

运行：

```powershell
mvn -f services/admin-service/pom.xml test -Dtest=LostItemPublishedEventConsumerTest
```

实际结果：

```text
Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
-- in com.zjgsu.zcl.admin.messaging.LostItemPublishedEventConsumerTest
```

### 4.2 端到端异步流程测试

脚本入口：

```bash
bash scripts/message-test.sh
```

该脚本复用 `scripts/rabbitmq-test.sh` 的完整验证逻辑，实际检查：

- RabbitMQ 管理端可访问；
- `lostfound.admin.audit-pending.queue` 已声明；
- 正常发布失物后，`admin-service` 消费并创建 `audit_tasks`；
- `lost-service` 和 `admin-service` 日志中能找到同一个 `lostItemId`；
- 非法事件经过重试后进入死信队列。

实际输出（2026-12-06 运行）：

```text
2. 正常发布：生产事件 → 消费事件 → 生成待审核任务
  发布前 audit_tasks 行数: 4
  [PASS] 失物发布成功（HTTP 200，失物 ID=68）
  [PASS] admin-service 已消费并创建待审核任务（PENDING，eventId=e12164e7-8af9-48ae-af6f-c941bee359fc）
  [PASS] admin-service 日志包含消费记录（lostItemId=68）
  [PASS] lost-service 日志包含发送记录（lostItemId=68）
3. 异常事件：消费者报错并进入死信队列
  发送前死信队列消息数: 4
  [PASS] 非法事件已路由到业务交换机
  [PASS] 非法事件进入死信队列（4 → 5）
  [PASS] admin-service 已记录非法事件错误日志（INVALID_EVENT）
============================================================
结果：PASS=11  FAIL=0
============================================================
```

### 4.3 完整测试结果

```text
lost-service  ：Tests run: 5, Failures: 0, Errors: 0, Skipped: 0
admin-service ：Tests run: 11, Failures: 0, Errors: 0, Skipped: 0
RabbitMQ 脚本 ：PASS=11, FAIL=0
```

### 4.4 截图

建议保存为 `docs/homework/week-11/screenshots/message-test-pass.png`：

```text
bash scripts/message-test.sh
结果：PASS=11  FAIL=0
```
