# Week 12 截图目录

本目录已补充以下 5 张关键截图：

1. `00-compose-config.png`：`compose.yaml` 中 `admin-service` / `admin-service-b` 的关键配置，包括不同宿主端口、不同 `INSTANCE_ID` 和共享 `admin-db`。
2. `01-compose-two-instances.png`：`docker compose ps` 中 `admin-service` 与 `admin-service-b` 两个实例、端口和运行状态。
3. `02-nacos-admin-instances.png`：Nacos 控制台中 `admin-service`（分组 `ZCL_GROUP`）的两个健康实例。
4. `03-instance-logs.png`：A/B 分别处理审核写入和查询的关键日志，包含双实例阶段 A/B 都读取原记录 `lostItemId=84` 的证据，日志中包含 `instance=admin-service-1`、`instance=admin-service-b-1`。
5. `04-scaling-test-result.png`：`bash scripts/scaling-test.sh` 的完整输出，包含原/新实例容器 ID、`PASS=22 FAIL=0` 和本次新建数据 ID。

本次截图对应运行数据：

```text
lostItemId=84/85/86
auditRecordId=16/17/18
原容器 ID（admin-service A）：477826d6bcdae205ba8d984d9aa533698d0e079883de046c98f15325562a3e95
新实例容器 ID（admin-service-b）：4cf6a18275144300589ed264ac9b71e7aa84147f236a4bf1ccff353ce81e0288
```

截图未展示 `.env` 文件、Nacos/RabbitMQ/MySQL 密码、JWT Token 或 `Authorization` 请求头；Nacos 截图右上角用户区域已遮盖。

Nacos 控制台：`http://localhost:18080`。

日志查看示例：

```bash
docker compose logs --no-color admin-service admin-service-b \
  | grep "instance=" | grep -E "lostItemId=(84|85|86)"
```

如后续重新运行脚本并更换了 ID，请同步替换日志过滤命令中的 `84|85|86`。
