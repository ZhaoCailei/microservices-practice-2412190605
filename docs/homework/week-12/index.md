# 第十二周作业：应用实例扩容与验证

> 本次验证时间：2026-12-22
>
> 扩容对象：`admin-service`（审核服务）
>
> 主要改动：[compose.yaml](../../../compose.yaml)、[AdminController.java](../../../services/admin-service/src/main/java/com/zjgsu/zcl/admin/controller/AdminController.java)、[scaling-test.sh](../../../scripts/scaling-test.sh)

## 1. 扩容方案

### 1.1 选择对象与理由

选择 **`admin-service`（审核记录服务）** 作为本次应用扩容对象。

| 选择依据 | 说明 |
|---|---|
| 数据库持久化 | 使用独立的 `admin-db`，审核结论写入 `audit_records` 表 |
| 已有业务写接口 | `POST /api/admin/audits` 新建审核记录并返回数据库生成的 `id` |
| 已有业务读接口 | `GET /api/admin/audits/{lostItemId}` 按失物 ID 查询；`GET /api/admin/audits` 查询列表 |
| 网关已支持服务名路由 | 网关注册的路由为 `lb://admin-service`，没有写死实例 IP 或端口 |
| 业务数据可共享 | A、B 两个实例连接同一个 `admin-db`，任一副本写入后，另一副本能读到 |
| 对现有设计的侵入较小 | 不需要新增数据库表、修改实体字段或修改网关路由；只需要新增实例配置和实例日志 |

`HikariDataSource` 日志已确认该服务连接的是 `jdbc:mysql://admin-db:3306/admin_db`。

之所以不选：

- `user-service`：已有两个实例，但当前主要是登录和用户查询，没有创建/更新用户的业务写接口，不能直接完成“新建数据 IDs 在扩容过程中贯穿核对”的要求；
- `lost-service`：目前只有发布失物的写接口，没有失物查询的读接口，需要额外补充业务读接口；
- `admin-service` 的审核记录接口已经同时具备读和写，最适合本次应用扩展示例。

### 1.2 服务职责、数据库和读写接口

`admin-service` 的主要职责：

1. 提供审核结论的写入和查询；
2. 消费 `lost-service` 发布的 `LostItemPublishedEvent`，为失物异步生成待审核任务；
3. 通过 `admin-db` 持久化审核任务和审核结论。

本次扩容验证重点使用审核结论接口：

| 接口（经网关） | 用途 | 数据库操作 | 关键返回字段 |
|---|---|---|---|
| `POST /api/admin/audits` | 新建审核结论 | 向 `audit_records` 插入记录 | `id`、`lostItemId`、`status` |
| `GET /api/admin/audits/{lostItemId}` | 按失物 ID 查询审核结论 | 查询 `audit_records` | `id`、`lostItemId`、`status` |
| `GET /api/admin/audits` | 查询全部审核记录 | 查询 `audit_records` | 审核记录列表 |

由于网关对 `/api/admin/**` 有 ADMIN 角色校验，验证脚本先用管理员测试账号登录，再带着 Token 调用上面的接口。Token 只在脚本变量和请求头中使用，不写入文档、不输出到终端。

共享的数据结构（沿用已有设计，本次没有改表）：

```text
admin-db / admin_db
  └── audit_records
        ├── id            主键，数据库自增
        ├── lost_item_id  失物 ID，业务关联字段
        └── status        审核状态（APPROVED / REJECTED）
```

`admin-service` 同时还有 `audit_tasks` 表用于 RabbitMQ 消费产生的待审核任务，但本次验证的读写主链路是审核结论接口，不依赖新增的 Outbox 或 Saga。

### 1.3 实例、服务和数据库对应关系

```text
                        浏览器 / curl
                             │
                             ▼
                    Gateway :8080
                  Path=/api/admin/**
                             │
                             ▼
                    lb://admin-service
                    （Nacos 服务发现）
                       │             │
          ┌────────────┘             └────────────┐
          ▼                                       ▼
  admin-service A                         admin-service B
  compose 服务名：admin-service            compose 服务名：admin-service-b
  INSTANCE_ID：admin-service-1            INSTANCE_ID：admin-service-b-1
  宿主机 8083 → 容器 8083                 宿主机 18083 → 容器 8083
          │                                       │
          └──────────────┬────────────────────────┘
                         ▼
                 admin-db :3306
                     admin_db
```

关键点：

- 两个实例使用**同一份** `services/admin-service` 代码和同一个镜像构建上下文；
- 两个实例注册到 Nacos 的服务名都是 `admin-service`，只是 `INSTANCE_ID` 不同；
- 网关只配置 `lb://admin-service`，因此不需要把 B 的地址写进网关配置；
- 两个实例的 `DB_HOST` 都是 `admin-db`，共享同一份数据库；
- A 和 B 的容器端口都保持 `8083`，宿主机端口分别使用 `8083` 和 `18083`，避免宿主机端口冲突。

### 1.4 单实例、双实例和恢复单实例三个阶段

| 阶段 | 部署方式 | admin-service 实例 | 验证目的 |
|---|---|---|---|
| 单实例 | 只运行 A | A | 建立基线：经网关新建并读取一条记录 |
| 双实例 | A、B 同时运行 | A + B | 验证 B 能访问旧数据，且请求能分发到两个实例 |
| 停掉原实例 | 停止 A，仅保留 B | B | 验证原实例下线后业务仍可读写 |
| 恢复单实例 | 重启 A，停止 B | A | 验证缩容后历史数据仍能读取，并恢复单实例运行状态 |

脚本中的部署命令逻辑：

```bash
# 单实例：停止 B，只保留 A
docker compose stop admin-service-b
docker compose up -d admin-service

# 双实例：启动 B
docker compose up -d admin-service-b

# 停掉原实例：停止 A，只保留 B
docker compose stop admin-service

# 恢复单实例：重启 A，再停止 B
docker compose up -d admin-service
docker compose stop admin-service-b
```

本次只控制 `admin-service` 的实例。`user-service`、`lost-service`、网关、Nacos、RabbitMQ 和三个数据库仍作为前置依赖运行。

### 1.5 为什么两个实例需要访问同一份业务数据

两个实例只是同一个服务的两个运行副本，不是两个独立业务系统：

1. 客户端通过网关调用 `POST /api/admin/audits`，请求可能落在 A，也可能落在 B；
2. 写入后的 `audit_records` 只存在于共享的 `admin-db` 中；
3. 下一次经网关调用 `GET /api/admin/audits/{lostItemId}`，可能被负载均衡到另一个实例；
4. 如果两个实例各自使用不同的数据库，另一个实例就读不到刚写入的审核结论，业务数据将不一致。

因此，本次扩容保持“一个 `admin-db`、两个 `admin-service` 实例”的结构：两个实例各自持有 JVM 和数据源，但最终连接到同一份业务数据。这里没有使用数据库复制、分片或分布式事务。

### 1.6 增加应用实例后数据库连接数如何变化

本项目的业务服务没有显式配置 HikariCP 的 `maximum-pool-size`，按 Spring Boot 引入的 HikariCP 默认值估算，每个服务 JVM 的连接池上限约为 **10** 个连接。

按 `admin-service` 自身对 `admin-db` 的连接上限估算：

| 阶段 | admin-service 实例数 | 应用连接池上限（约） | 说明 |
|---|---:|---:|---|
| 单实例 | 1 | 最多约 10 | 一个 JVM 持有自己的连接池 |
| 双实例 | 2 | 最多约 20 | 两个 JVM 各自拥有池，连接数上限近似相加 |
| 恢复单实例 | 1 | 最多约 10 | B 停止后其连接池释放 |

需要注意：

- 这是**上限**，不是每个时刻一定有 20 条活跃连接；实际连接数取决于并发和连接池填充情况；
- MySQL 8.4 默认 `max_connections` 为 151，项目没有显式覆盖该值；
- 扩容应用实例会增加数据库连接压力，这也是为什么不能无限制地增加副本数；
- 本次没有做数据库复制或分片，也没有做数据库连接数的压测；数据库仍是单个 `admin-db`。

## 2. 多实例配置

### 2.1 `compose.yaml` 配置

在 [compose.yaml](../../../compose.yaml) 中：

1. 为原来的 `admin-service` 注入实例标识：

```yaml
admin-service:
  environment:
    # 其余数据库、Nacos、RabbitMQ 环境变量沿用原有配置
    INSTANCE_ID: admin-service-1
```

2. 增加 `admin-service-b`，使用同一个构建上下文、同一个服务名和同一个数据库：

```yaml
admin-service-b:
  build:
    context: ./services/admin-service
  ports:
    - "18083:8083" # 宿主机 18083 -> 容器 8083
  environment:
    DB_HOST: admin-db
    # Nacos、RabbitMQ、管理员数据库凭据等环境变量与 A 保持一致
    INSTANCE_ID: admin-service-b-1
  depends_on:
    nacos:
      condition: service_started
    admin-db:
      condition: service_healthy
    rabbitmq:
      condition: service_healthy
  networks:
    - micro-net
```

实际的完整环境变量、依赖和网络配置已写在 [compose.yaml](../../../compose.yaml) 中。两个实例都没有在网关配置中单独登记，网关继续使用：

```yaml
- id: admin-service-route
  uri: lb://admin-service
  predicates:
    - Path=/api/admin/**
```

![compose.yaml 中 admin-service A/B 关键配置](screenshots/00-compose-config.png)

A/B 都没有设置 `container_name`；宿主机端口分别为 `8083` 和 `18083`；`INSTANCE_ID` 分别为 `admin-service-1` 和 `admin-service-b-1`；两者 `DB_HOST` 都是 `admin-db`。

### 2.2 实例日志

在 [AdminController.java](../../../services/admin-service/src/main/java/com/zjgsu/zcl/admin/controller/AdminController.java) 中增加 `INSTANCE_ID` 读取和操作日志：

```java
private final String instanceId = System.getenv().getOrDefault("INSTANCE_ID",
        System.getenv().getOrDefault("HOSTNAME", "local"));
```

- 审核写入成功后记录实例、审核记录 ID、失物 ID 和状态；
- 按失物 ID 查询时记录实例、失物 ID、是否找到和状态；
- 查询全部审核记录时记录实例和记录数量。

例如：

```text
admin-service-1   | instance=admin-service-1 审核写入成功: auditRecordId=16, lostItemId=84, status=APPROVED
admin-service-b-1 | instance=admin-service-b-1 审核查询: lostItemId=84, found=true, status=APPROVED
```

这类日志不改变任何业务接口的返回值，只用于证明“请求实际由哪个实例处理”。日志中不包含 JWT Token、密码或数据库连接密码。

### 2.3 构建与启动

首次构建并启动时，先启动基础设施，等 Nacos 就绪后再启动业务服务：

```bash
# 数据库、RabbitMQ、Nacos
docker compose up -d user-db lost-db admin-db rabbitmq nacos

# 等待 Nacos 控制台可用（约 20 秒以上）
# 浏览器打开 http://localhost:18080 ，或检查 http://localhost:8848/nacos/

# 构建 admin-service A/B（二者使用同一份代码）
docker compose build admin-service admin-service-b

# 启动业务服务和网关
docker compose up -d --no-build user-service user-service-b lost-service \
  admin-service admin-service-b gateway-service
```

说明：

- 本次没有启动工作区中额外的 `user-service-c`；
- 如果 Nacos 刚启动时业务服务已经先启动，可能出现 `Client not connected` 的注册失败；等 Nacos 就绪后重启业务服务即可。脚本的环境检查和重试逻辑以实例真正就绪、网关发现刷新后的结果为准。

### 2.4 扩容与缩容命令

本次采用“两个显式 Compose 服务、同一个 Nacos 服务名”的方式。单实例 A 已运行时，启动 B 即扩容到两个实例：

```bash
# 扩容到两个实例（A 保持运行）
docker compose up -d admin-service admin-service-b

# 仅启动 B 也可以；A 已经运行时会被保留
docker compose up -d admin-service-b

# 检查两个实例
docker compose ps admin-service admin-service-b
```

缩容回单实例：

```bash
docker compose stop admin-service-b
```

验证脚本会自动执行扩容、停止 A、重启 A、停止 B 等步骤，并在结束时恢复到“A 运行、B 停止”的单实例状态。

### 2.5 作业系统提交说明

可直接粘贴到作业系统的说明文字：

> 使用 Docker Compose 将 `admin-service` 扩容为两个实例：`admin-service`（宿主 8083）和 `admin-service-b`（宿主 18083）。两个实例均健康运行，并以同一个服务名 `admin-service` 注册到 Nacos，Nacos 显示 2 个健康实例；两个实例通过 `INSTANCE_ID` 和地址区分，并共享 `admin-db`。网关继续通过 Nacos 服务发现使用 `lb://admin-service` 转发业务请求。验证脚本经网关完成单实例、双实例、停止原实例、恢复单实例四个阶段：单实例阶段创建基线记录 `lostItemId=84`、`auditRecordId=16`，双实例阶段重复查询该记录并由 A、B 分别处理，停掉原容器后由 B 继续读写 `lostItemId=85/86`，恢复原容器并缩容后仍能读取全部三条记录。通过实例日志中的 `instance=admin-service-1` 和 `instance=admin-service-b-1` 识别处理请求的实例；原容器 ID 为 `477826d6bcdae205ba8d984d9aa533698d0e079883de046c98f15325562a3e95`，结果为 `PASS=22 FAIL=0`。

## 3. 扩容验证

### 3.1 验证脚本

新增 [scripts/scaling-test.sh](../../../scripts/scaling-test.sh)，可从仓库根目录重复执行：

```bash
bash scripts/scaling-test.sh
```

验证过程中实际使用的实例生命周期命令（与脚本内部一致）：

```bash
# 单实例基线：A 运行，B 停止
docker compose up -d admin-service
docker compose stop admin-service-b

# 扩容：启动 B，与 A 共同注册为 admin-service
docker compose up -d admin-service-b

# 停止扩容前的原容器 A，只保留 B
docker compose stop admin-service

# 恢复原容器 A，并缩容回单实例
docker compose start admin-service
docker compose stop admin-service-b
```

脚本的关键设计：

- 所有业务读写都发送到 `http://localhost:8080`，经网关和 Nacos 发现调用 `admin-service`，不使用 `8083`/`18083` 直连端口代替网关验证；
- 每次运行生成新的运行标识，先经 `lost-service` 新建失物记录，再经 `admin-service` 新建审核记录；
- 使用同一次新建得到的 `lostItemId`、`auditRecordId`、`status` 贯穿后续读取核对；
- 检查 A、B 两个实例的日志，确认请求实际由哪个实例处理；
- 记录原容器 A 的 Docker 容器 ID，并在恢复阶段确认仍启动同一个容器；
- 不调用 Nacos 管理接口，也不删除、清空已有业务数据；每次运行只新增本次实验记录；
- 健康检查、Nacos 注册、网关发现刷新都设置循环上限，避免无限等待；
- 关键步骤失败时最终返回非 0 退出码；
- 结束时恢复“A 运行、B 停止”的单实例状态，异常退出时也有 trap 做恢复；
- 不在终端输出登录响应和 Token。

### 3.2 实际运行结果

实际执行 `bash scripts/scaling-test.sh`，命令退出码为 `0`。本次原实例 A 容器 ID 为 `477826d6bcdae205ba8d984d9aa533698d0e079883de046c98f15325562a3e95`，新实例 B 容器 ID 为 `4cf6a18275144300589ed264ac9b71e7aa84147f236a4bf1ccff353ce81e0288`。完整输出如下：

```text
============================================================
 Week 12：admin-service 应用实例扩容验证
============================================================
0. 环境检查
  [PASS] 前置服务健康：gateway-service
  [PASS] 前置服务健康：user-service
  [PASS] 前置服务健康：lost-service
  本次运行标识：20261223145947-6421-775（每次运行都会新建失物和审核记录）
  [ok] admin-service A 健康检查通过（http://localhost:8083/actuator/health）
  [info] 原容器 ID（admin-service A）：477826d6bcdae205ba8d984d9aa533698d0e079883de046c98f15325562a3e95
  [PASS] 管理员经网关登录成功（Token 不输出）
  [PASS] 网关已能发现 admin-service
1. 单实例阶段（只运行 admin-service A）
  [new data] 阶段 single 新建失物 lostItemId=84
  [new data] 阶段 single 新建审核记录 auditRecordId=16，lostItemId=84，status=APPROVED
  [PASS] 单实例读取：经网关读取成功，id=16，lostItemId=84，status=APPROVED
  [PASS] 实例 A 日志确认处理了本次审核写入（lostItemId=84）
  [PASS] 实例 A 日志确认处理了本次审核读取（lostItemId=84）
2. 双实例阶段（启动 admin-service-b，与 A 共同注册为 admin-service）
  [ok] admin-service B 健康检查通过（http://localhost:18083/actuator/health）
  [info] 新实例容器 ID（admin-service-b）：4cf6a18275144300589ed264ac9b71e7aa84147f236a4bf1ccff353ce81e0288
  [PASS] 双实例均处理过扩容前记录的读取：A=admin-service-1，B=admin-service-b-1（lostItemId=84）
  [new data] 阶段 dual 新建失物 lostItemId=85
  [new data] 阶段 dual 新建审核记录 auditRecordId=17，lostItemId=85，status=APPROVED
  [PASS] 双实例读取：经网关读取成功，id=17，lostItemId=85，status=APPROVED
  [PASS] 双实例均处理过同一记录的读取：A=admin-service-1，B=admin-service-b-1（lostItemId=85）
3. 停掉原实例（仅保留 admin-service-b）
  [ok] admin-service B 健康检查通过（http://localhost:18083/actuator/health）
  [ok] 网关连续 4 次成功，旧实例路由缓存已刷新
  [PASS] 原实例 A 已停止，网关仍能通过 B 访问 admin-service
  [PASS] 停掉 A 后读取旧记录 1：经网关读取成功，id=16，lostItemId=84，status=APPROVED
  [PASS] 停掉 A 后读取旧记录 2：经网关读取成功，id=17，lostItemId=85，status=APPROVED
  [new data] 阶段 only-b 新建失物 lostItemId=86
  [new data] 阶段 only-b 新建审核记录 auditRecordId=18，lostItemId=86，status=APPROVED
  [PASS] 停掉 A 后通过 B 写入并读取新记录：经网关读取成功，id=18，lostItemId=86，status=APPROVED
  [PASS] 实例 B 日志确认处理了停掉 A 后的审核写入（lostItemId=86）
4. 恢复单实例（重启 A、停止 B）
  [ok] admin-service A 健康检查通过（http://localhost:8083/actuator/health）
  [PASS] 恢复的是原实例 A 容器（容器 ID 未变化）
  [ok] 网关连续 4 次成功，旧实例路由缓存已刷新
  [PASS] 已恢复单实例：A 运行，B 停止
  [PASS] 缩容后读取旧记录 1：经网关读取成功，id=16，lostItemId=84，status=APPROVED
  [PASS] 缩容后读取旧记录 2：经网关读取成功，id=17，lostItemId=85，status=APPROVED
  [PASS] 缩容后读取旧记录 3：经网关读取成功，id=18，lostItemId=86，status=APPROVED
  [PASS] 缩容后 admin-service-b 未运行
============================================================
 结果：PASS=22  FAIL=0
 本次新建记录：lostItemId=84/85/86，auditRecordId=16/17/18
 原容器 ID（admin-service A）：477826d6bcdae205ba8d984d9aa533698d0e079883de046c98f15325562a3e95
 新实例容器 ID（admin-service-b）：4cf6a18275144300589ed264ac9b71e7aa84147f236a4bf1ccff353ce81e0288
============================================================
扩容验证全部通过
```

本次经网关得到的关键响应（Token 未输出）：

```json
{"id":16,"lostItemId":84,"status":"APPROVED"}
{"id":17,"lostItemId":85,"status":"APPROVED"}
{"id":18,"lostItemId":86,"status":"APPROVED"}
```

- 单实例基线记录：`lostItemId=84`、`auditRecordId=16`；
- 双实例阶段记录：`lostItemId=85`、`auditRecordId=17`；
- 停掉 A 后新记录：`lostItemId=86`、`auditRecordId=18`；
- 恢复单实例后，A 再次读取 84/85/86，三组 `id/lostItemId/status` 一致。

### 3.3 分项核对

| 验证项 | 结果 |
|---|---|
| 网关转发 | 业务请求均通过 `http://localhost:8080`，没有绕过网关直接调用 admin-service |
| 多实例配置 | Nacos 中 `admin-service` 在上线后有两个实例；Compose 中 A、B 共享 `admin-db` |
| 双实例请求 | 扩容后重复查询原记录 `lostItemId=84`，A/B 日志均出现；新建的 `lostItemId=85` 也被 A、B 分别处理读取 |
| 新实例读取旧数据 | B 在双实例阶段启动后，读取了单实例阶段由 A 创建的 `lostItemId=84`；A 也在双实例阶段再次读取该原记录 |
| 停掉原实例后的读写 | 停止 A 后，经网关继续读取 `84/85`，并新建/读取 `86`，均由 B 完成 |
| 缩容后的数据 | 重启 A、停止 B 后，通过 A 读取本次运行创建的 `84/85/86`，记录内容和 ID 均一致 |
| 数据库持久化 | 读写都落在 `admin-db`；单实例、双实例和恢复单实例阶段读到的审核记录 `id/lostItemId/status` 一致 |
| 脚本可重复性 | 重复执行成功，每次生成新的失物和审核记录 ID，关键检查失败会以非 0 退出码结束 |

### 3.4 验证时的实例日志证据

过滤日志命令：

```bash
docker compose logs --no-color admin-service admin-service-b | grep "instance=" | grep -E "lostItemId=(84|85|86)"
```

实际日志节选（均为本次验证创建的数据）：

```text
admin-service-1 | instance=admin-service-1 审核写入成功: auditRecordId=16, lostItemId=84, status=APPROVED
admin-service-1 | instance=admin-service-1 审核查询: lostItemId=84, found=true, status=APPROVED
admin-service-b-1 | instance=admin-service-b-1 审核查询: lostItemId=84, found=true, status=APPROVED
admin-service-1 | instance=admin-service-1 审核写入成功: auditRecordId=17, lostItemId=85, status=APPROVED
admin-service-b-1 | instance=admin-service-b-1 审核查询: lostItemId=85, found=true, status=APPROVED
admin-service-1 | instance=admin-service-1 审核查询: lostItemId=85, found=true, status=APPROVED
admin-service-b-1 | instance=admin-service-b-1 审核查询: lostItemId=84, found=true, status=APPROVED
admin-service-b-1 | instance=admin-service-b-1 审核查询: lostItemId=85, found=true, status=APPROVED
admin-service-b-1 | instance=admin-service-b-1 审核写入成功: auditRecordId=18, lostItemId=86, status=APPROVED
admin-service-b-1 | instance=admin-service-b-1 审核查询: lostItemId=86, found=true, status=APPROVED
admin-service-1 | instance=admin-service-1 审核查询: lostItemId=84, found=true, status=APPROVED
admin-service-1 | instance=admin-service-1 审核查询: lostItemId=85, found=true, status=APPROVED
admin-service-1 | instance=admin-service-1 审核查询: lostItemId=86, found=true, status=APPROVED
```

这些日志分别证明了：

- A 在单实例阶段完成了 `lostItemId=84` 的写入和读取；
- B 启动后，A 和 B 都在双实例阶段处理了扩容前记录 `lostItemId=84` 的读取，并且 A/B 都处理过 `lostItemId=85`；
- A 停止后，B 通过网关读取旧记录 `84/85`，并写入、读取新记录 `lostItemId=86`；
- B 停止、A 恢复后，A 仍能读取本次运行形成的全部三条审核结论。

### 3.5 截图

截图放在 `docs/homework/week-12/screenshots/`。本次已补充以下 5 张关键截图：

| 文件名 | 截图内容 |
|---|---|
| `00-compose-config.png` | `compose.yaml` 中 A/B 两个实例的关键配置 |
| `01-compose-two-instances.png` | `docker compose ps` 中 A/B 两个实例、端口和运行状态 |
| `02-nacos-admin-instances.png` | Nacos 控制台中 `admin-service` 的两个健康实例 |
| `03-instance-logs.png` | A/B 分别处理审核写入和查询的关键日志，含双实例阶段 A/B 都读取原记录 `lostItemId=84` |
| `04-scaling-test-result.png` | 验证脚本完整输出，包含原/新实例容器 ID、`PASS=22 FAIL=0` 和本次数据 ID |

![compose.yaml 中 A/B 两个实例的关键配置](screenshots/00-compose-config.png)

![Compose 中 admin-service 的两个实例](screenshots/01-compose-two-instances.png)

![Nacos 中 admin-service 的两个实例](screenshots/02-nacos-admin-instances.png)

![admin-service 实例日志](screenshots/03-instance-logs.png)

![扩容验证脚本运行结果](screenshots/04-scaling-test-result.png)

截图注意事项（后续重新截图时）：

- 不要截到 `.env` 文件、Nacos 登录密码、RabbitMQ 登录密码、JWT Token 或 `Authorization` 请求头；
- Nacos 控制台页面如果显示登录信息，截图前请避开密码栏，或只截服务列表区域；
- 可以只截日志中 `instance=...` 相关行，避免把服务启动日志里的连接信息完整露出。

本次截图未展示密码、Token 或 `Authorization` 请求头；Nacos 右上角用户区域已遮盖。恢复单实例的最终结果在 `04-scaling-test-result.png` 的第 4 阶段中展示，未再单独截图。

## 4. 文档与复盘

### 4.1 本次交付内容

| 类型 | 内容 |
|---|---|
| 扩容配置 | [compose.yaml](../../../compose.yaml)：增加 `admin-service-b`，给 A/B 注入 `INSTANCE_ID` |
| 服务代码 | [AdminController.java](../../../services/admin-service/src/main/java/com/zjgsu/zcl/admin/controller/AdminController.java)：增加实例标识和审核读写日志 |
| 验证脚本 | [scripts/scaling-test.sh](../../../scripts/scaling-test.sh)：单实例 → 双实例 → 停止原实例 → 恢复单实例的自动化验证 |
| 验证文档 | 本文件，包含扩容方案、多实例配置、验证结果和复盘说明 |
| 截图 | `docs/homework/week-12/screenshots/`，已补充配置、Compose、Nacos、实例日志和脚本结果 5 张关键截图 |

### 4.2 复盘说明

以下结论与第 3 节的实际命令、`PASS=22 FAIL=0` 输出、实例日志和截图一致。

#### 4.2.1 什么证据证明新增实例能够读取扩容前的数据？

单实例阶段经网关创建了 `lostItemId=84`、`auditRecordId=16`，A 的日志中有对应的写入和查询记录。启动新增实例 B 后，脚本继续经网关重复查询同一个 `lostItemId=84`；B 的日志出现 `instance=admin-service-b-1 审核查询: lostItemId=84, found=true, status=APPROVED`，A 的日志也再次出现对 `84` 的查询。也就是说，同一个业务 ID、相同的 `status`，在扩容前由 A 写入并读取，在扩容后又能从 A、B 两个实例读到；脚本第 2 阶段的 `[PASS] 双实例均处理过扩容前记录的读取` 和截图 `03-instance-logs.png` 均能对应这一证据。

#### 4.2.2 为什么停止一个应用实例后仍可继续服务？需要满足哪些就绪和依赖条件？

A、B 使用相同的 Nacos 服务名 `admin-service` 和分组 `ZCL_GROUP`，网关路由为 `lb://admin-service`，由 Spring Cloud LoadBalancer 从 Nacos 发现健康实例。停止 A 后，Nacos 将 A 摘除，B 仍健康并连接共享的 `admin-db`，因此网关可以把后续请求转发给 B，旧记录读取和新记录写入都能继续完成。脚本在停止 A 后先要求网关连续 4 次成功，再执行后续读写校验，结果见第 3 节阶段 3。

需要满足的就绪和依赖条件：

- Nacos 可用，B 已正常启动、注册为 `admin-service` 的健康实例；
- 网关的 Nacos 发现和本地 LoadBalancer 缓存已刷新，不再持续选择已停止的 A；
- B 的 `8083` 端口、健康检查和认证链路正常；
- 共享数据库 `admin-db` 可连接，且 B 能读取 A 之前写入的持久化数据；
- 服务启动所需的 RabbitMQ 等基础设施保持可用，B 能完成初始化。

本实验验证的是“实例停止后服务仍可用”，不承诺零中断：停止 A 后的短暂缓存窗口内仍可能出现 HTTP 000 或超时，脚本通过等待和重试避开这一窗口。

#### 4.2.3 如果数据库成为瓶颈或不可用，仅增加应用实例能否解决？为什么？

不能。A、B 两个实例仍然共享同一个 `admin-db`，所有实例的读写都要经过这个数据库。增加应用实例只能增加请求处理层的并发能力，不能增加数据库的 CPU、IO、连接数或存储容量；如果数据库连接池、查询性能或锁成为瓶颈，更多实例还可能加剧连接和锁竞争。如果数据库不可用，所有应用实例都会同时失败。要解决数据库侧问题，需要数据库扩容、连接池控制、读写分离、缓存或异步化等方案；本次实验没有实现这些，只验证了应用实例扩容和共享数据读取。

#### 4.2.4 记录本次遇到的一项配置问题或发现刷新现象；已核对哪些关键配置？

本次遇到的是**停止实例后网关本地 LoadBalancer 缓存短暂保留旧实例**的发现刷新现象：Nacos 已经摘除 A，但网关在短时间内仍可能选中已停止的 A，表现为 HTTP 000 或超时。处理方式是在脚本中加入 `wait_gateway_stable`，要求连续 4 次成功后才继续后续读写，并对读取操作保留重试；之后 B 正常处理旧记录读取和新记录写入。

另外，Nacos 冷启动时 gRPC 端口（9848）未就绪就启动业务服务，会出现 `Client not connected, current status:STARTING` 的注册失败，因此需要等 Nacos 就绪后再启动服务。已核对的关键配置包括：A/B 使用同一服务名 `admin-service`、同一分组 `ZCL_GROUP`，宿主端口分别为 `8083`/`18083`，`INSTANCE_ID` 分别为 `admin-service-1`/`admin-service-b-1`，未设置固定 `container_name`，A/B 的 `DB_HOST` 均为 `admin-db`，网关路由为 `lb://admin-service`。

#### 4.2.5 作业系统提交文字（不少于 50 个字符）

可直接粘贴：

> 本次实验通过 Docker Compose 将 admin-service 扩容为两个实例，二者以同一服务名注册到 Nacos，网关经服务发现负载均衡。经网关验证，扩容后 A、B 都能读取扩容前创建的审核记录，停止 A 后 B 仍能继续读写，恢复原容器并缩容后记录 ID 和状态保持一致（本次 lostItemId=84/85/86，PASS=22 FAIL=0）。结论是应用层多实例配合服务发现可以提高实例可用性；局限是两实例仍共享单个 admin-db，数据库若成为瓶颈或不可用，单纯增加应用实例不能解决，且本次未验证零中断、并发压测和自动扩缩容。

### 4.3 验证过程中发现的问题与处理

#### 问题一：Nacos 冷启动时业务服务先启动，注册失败

现象：Docker Desktop 冷启动时，数据库容器和 Nacos 容器虽然已经在运行，但 Nacos 的 gRPC 端口（9848）还没有完全就绪；业务服务启动时出现 `Client not connected, current status:STARTING`，随后 Spring Boot 启动失败。

处理：

- 先等待 Nacos 控制台/服务端可达，再启动业务服务；
- 脚本把前置服务的健康检查作为运行条件，避免在基础设施不可用时直接给出业务失败结论；
- 验证记录以实例真正启动、注册到 Nacos 且网关刷新后的结果为准。

#### 问题二：停止实例后，网关本地 LoadBalancer 缓存短暂保留旧实例

现象：停止 A 后，Nacos 已经推送了实例下线，但网关本地负载均衡缓存没有在第一次请求前立即完全刷新；个别请求仍会选中已停止的 A，导致短暂的 HTTP 000 或超时。只在一个请求失败后立即判定“扩容失败”是不准确的。

处理：

- 在脚本中增加 `wait_gateway_stable`：要求网关连续 4 次成功路由到当前存活实例；
- 对读取持久化审核记录的操作增加重试；
- 以实例就绪、Nacos 推送和网关缓存过期后的结果为准，验证业务能够恢复；
- 本次验证不宣称“停实例零中断”，题目也明确不要求零中断或性能压测。

#### 问题三：测试数据重复会导致审核记录冲突

`AuditService` 对同一 `lostItemId` 只允许一条审核结论。若脚本固定使用同一个 ID，重复运行会返回冲突，无法证明本次实验的新数据。

处理：

- 每次运行生成唯一的运行标识；
- 每次阶段都先经 `lost-service` 发布新的失物，取得新的 `lostItemId`；
- 再基于该新建失物生成审核记录，使用返回的 `auditRecordId` 和 `status` 进行后续读取核对；
- 因此脚本可以重复执行，且每次核对的是本次新建的同一组数据。

#### 问题四：日志和截图可能泄露认证信息

处理：

- 脚本不输出登录响应和 Token；
- 实例日志只打印 `instance`、审核 ID、失物 ID 和状态；
- 文档和截图注意事项中明确要求隐藏 `.env`、密码和 `Authorization` 等敏感信息。

### 4.4 复盘与边界

- 本次是**应用实例扩容**，数据库仍是单个 `admin-db`；没有实现数据库复制、分片、Outbox 或 Saga，符合题目要求；
- 两个实例的数据库连接池上限近似相加，后续如果继续增加 `admin-service` 副本，需要同时评估 MySQL 的连接上限和查询压力；
- 本次没有做并发压测、故障注入和零中断验证；重点验证实例停止、负载均衡切换和共享数据读取；
- `admin-service-b` 与 A 共用 RabbitMQ 队列，二者都可以消费失物事件；本次未把消息重复/消费分配作为主要验证对象，消费逻辑原有的幂等约束仍然保留；
- 脚本正常结束和异常结束时都会尝试恢复“A 运行、B 停止”的单实例状态，避免把环境留在半扩容状态。

### 4.5 评分项自查

| 评分项 | 本次对应内容 |
|---|---|
| 扩容方案（15%） | 第 1 节：服务职责、数据库、读写接口、A/B 拓扑、三阶段部署、共享数据原因和连接数分析 |
| 多实例配置（25%） | 第 2 节：Compose 双实例配置、统一服务名、实例端口、Nacos 注册、实例日志、构建启动命令 |
| 扩容验证（45%） | 第 3 节：经网关新建/读取、双实例分发日志、新实例读取旧数据、停原实例后的读写、恢复单实例后的数据、脚本重复运行 |
| 文档与复盘（15%） | 第 4 节：交付清单、复盘说明、问题与处理、边界说明；截图目录和隐私注意事项 |
