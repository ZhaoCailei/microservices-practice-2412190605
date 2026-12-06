#!/usr/bin/env bash
#
# 第十一周：RabbitMQ 集成验证脚本
#
# 验证流程：
#   1. RabbitMQ 管理端、lost-service、admin-service 可用，队列已声明
#   2. 正常发布失物 → lost-service 发送事件 → admin-service 消费 → 生成 PENDING 待审核任务
#   3. 发送一条缺少字段的非法事件 → 消费者记录错误并拒绝 → 进入死信队列
#
# 用法（在仓库根目录，Git Bash / macOS / Linux）：
#   bash scripts/rabbitmq-test.sh
#
# 可用环境变量覆盖默认值：
#   LOST_URL、ADMIN_URL、RABBITMQ_MGMT_URL、RABBITMQ_USER、RABBITMQ_PASSWORD
#
# 前提：
#   docker compose up -d --build rabbitmq lost-service admin-service

set -u
set -o pipefail

LOST_URL="${LOST_URL:-http://localhost:8082}"
ADMIN_URL="${ADMIN_URL:-http://localhost:8083}"
RABBITMQ_MGMT_URL="${RABBITMQ_MGMT_URL:-http://localhost:15672}"

# 与 compose.yaml 的默认值保持一致；如果 .env 覆盖了，脚本也读取 .env
read_env() {
  local key="$1" default="$2" value=""
  if [ -f .env ]; then
    value="$(grep -E "^${key}=" .env 2>/dev/null | tail -n1 | cut -d= -f2- | tr -d '\r')"
  fi
  printf '%s' "${value:-$default}"
}

RABBITMQ_USER="${RABBITMQ_USER:-$(read_env RABBITMQ_USER lostfound)}"
RABBITMQ_PASSWORD="${RABBITMQ_PASSWORD:-$(read_env RABBITMQ_PASSWORD lostfound_pwd)}"
RABBITMQ_VHOST="${RABBITMQ_VHOST:-$(read_env RABBITMQ_VHOST /)}"

EXCHANGE="lostfound.lost-item.exchange"
QUEUE="lostfound.admin.audit-pending.queue"
ROUTING_KEY="lost.item.published"
DLQ="lostfound.admin.audit-pending.dlq"

PASS=0
FAIL=0

ok() { PASS=$((PASS + 1)); echo "  [PASS] $*"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $*"; }

http_code() { curl -s -o /dev/null -w "%{http_code}" "$@"; }

admin_db_query() {
  docker compose exec -T admin-db \
    sh -c "mysql -u\"\$MYSQL_USER\" -p\"\$MYSQL_PASSWORD\" -N admin_db -e \"$1\"" \
    2>/dev/null | tr -d '\r'
}

queue_count() {
  docker compose exec -T rabbitmq rabbitmqctl -q list_queues name messages 2>/dev/null \
    | tr -d '\r' \
    | awk -v q="$1" '$1 == q { print $2 }' \
    | tail -n1
}

wait_for_queue() {
  local i
  for i in $(seq 1 30); do
    if docker compose exec -T rabbitmq rabbitmqctl -q list_queues name 2>/dev/null \
        | tr -d '\r' | grep -Fxq "$QUEUE"; then
      return 0
    fi
    sleep 2
  done
  return 1
}

if [ ! -f compose.yaml ]; then
  echo "请在仓库根目录执行：bash scripts/rabbitmq-test.sh" >&2
  exit 2
fi

echo "============================================================"
echo " RabbitMQ 集成验证：失物发布 → 审核待办"
echo "============================================================"

# ------------------------------------------------------------------
echo "1. 环境检查"
# ------------------------------------------------------------------
if [ "$(http_code -u "$RABBITMQ_USER:$RABBITMQ_PASSWORD" "$RABBITMQ_MGMT_URL/api/overview")" = "200" ]; then
  ok "RabbitMQ 管理端可访问（$RABBITMQ_MGMT_URL，用户 $RABBITMQ_USER）"
else
  bad "RabbitMQ 管理端不可访问或认证失败（$RABBITMQ_MGMT_URL）"
fi

for entry in "lost-service:$LOST_URL" "admin-service:$ADMIN_URL"; do
  name="${entry%%:*}"
  url="${entry#*:}"
  if [ "$(http_code "$url/actuator/health")" = "200" ]; then
    ok "$name 健康接口正常（$url）"
  else
    bad "$name 健康接口异常（$url）"
  fi
done

if wait_for_queue; then
  ok "业务队列已声明：$QUEUE"
else
  bad "等待业务队列超时：$QUEUE（检查 rabbitmq 与 admin-service 日志）"
fi

# ------------------------------------------------------------------
echo "2. 正常发布：生产事件 → 消费事件 → 生成待审核任务"
# ------------------------------------------------------------------
baseline_tasks="$(admin_db_query "SELECT COUNT(*) FROM audit_tasks;")"
echo "  发布前 audit_tasks 行数: ${baseline_tasks:-未知}"

response="$(curl -sS -w $'\n%{http_code}' \
  -H 'Content-Type: application/json' \
  -d "{\"itemName\":\"rabbitmq-test-$(date +%s)-$RANDOM\",\"feature\":\"rabbitmq-integration-test\",\"userId\":1}" \
  "$LOST_URL/api/lost-items")"
body="$(printf '%s' "$response" | sed '$d')"
code="$(printf '%s' "$response" | tail -n1)"
item_id="$(printf '%s' "$body" | sed -n 's/.*"id":\([0-9][0-9]*\).*/\1/p')"

if [ "$code" = "200" ] && [ -n "$item_id" ]; then
  ok "失物发布成功（HTTP 200，失物 ID=$item_id）"
else
  bad "失物发布失败（HTTP $code，body=$body）"
fi

if [ -n "$item_id" ]; then
  task_row=""
  for _ in $(seq 1 30); do
    task_row="$(admin_db_query "SELECT CONCAT(status, ':', event_id) FROM audit_tasks WHERE lost_item_id=$item_id LIMIT 1;")"
    [ -n "$task_row" ] && break
    sleep 1
  done

  if [ -n "$task_row" ]; then
    status="${task_row%%:*}"
    event_id="${task_row#*:}"
    if [ "$status" = "PENDING" ]; then
      ok "admin-service 已消费并创建待审核任务（PENDING，eventId=$event_id）"
    else
      bad "待审核任务状态不是 PENDING：$status"
    fi
  else
    bad "等待 audit_tasks 记录超时（lostItemId=$item_id）"
  fi

  if docker compose logs --tail=200 admin-service 2>/dev/null \
      | tr -d '\r' | grep -q "lostItemId=$item_id"; then
    ok "admin-service 日志包含消费记录（lostItemId=$item_id）"
  else
    bad "admin-service 日志未找到消费记录（lostItemId=$item_id）"
  fi

  if docker compose logs --tail=200 lost-service 2>/dev/null \
      | tr -d '\r' | grep -q "lostItemId=$item_id"; then
    ok "lost-service 日志包含发送记录（lostItemId=$item_id）"
  else
    bad "lost-service 日志未找到发送记录（lostItemId=$item_id）"
  fi
fi

# ------------------------------------------------------------------
echo "3. 异常事件：消费者报错并进入死信队列"
# ------------------------------------------------------------------
before_dlq="$(queue_count "$DLQ")"
: "${before_dlq:=0}"
echo "  发送前死信队列消息数: $before_dlq"

publish_response="$(curl -sS -u "$RABBITMQ_USER:$RABBITMQ_PASSWORD" \
  -H 'content-type: application/json' \
  -d '{"properties":{},"routing_key":"lost.item.published","payload":"{\"eventType\":\"LostItemPublishedEvent\"}","payload_encoding":"string"}' \
  "$RABBITMQ_MGMT_URL/api/exchanges/%2F/${EXCHANGE}/publish")"

if printf '%s' "$publish_response" | grep -q '"routed":true'; then
  ok "非法事件已路由到业务交换机"
else
  bad "非法事件路由失败：$publish_response"
fi

after_dlq="$before_dlq"
for _ in $(seq 1 30); do
  after_dlq="$(queue_count "$DLQ")"
  : "${after_dlq:=0}"
  [ "$after_dlq" -gt "$before_dlq" ] && break
  sleep 1
done

if [ "$after_dlq" -gt "$before_dlq" ]; then
  ok "非法事件进入死信队列（$before_dlq → $after_dlq）"
else
  bad "死信队列未增加（$before_dlq → $after_dlq）"
fi

if docker compose logs --tail=200 admin-service 2>/dev/null \
    | tr -d '\r' | grep -q "INVALID_EVENT"; then
  ok "admin-service 已记录非法事件错误日志（INVALID_EVENT）"
else
  bad "admin-service 未记录 INVALID_EVENT 错误日志"
fi

# ------------------------------------------------------------------
echo "============================================================"
echo "结果：PASS=$PASS  FAIL=$FAIL"
echo "============================================================"
[ "$FAIL" -eq 0 ] || exit 1
