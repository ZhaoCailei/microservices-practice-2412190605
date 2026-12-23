#!/usr/bin/env bash
#
# Week 12：admin-service 应用实例扩容验证
#
# 验证目标：
#   1. 单实例：创建一条失物记录和审核记录，经网关读取；
#   2. 双实例：启动 admin-service-b，重复读取扩容前记录，确认 A/B 都处理过网关请求；
#   3. 停掉原实例：只保留 admin-service-b，继续读取旧记录并写入、读取新记录；
#   4. 恢复单实例：重启原实例 A、停止 B，确认容器 ID 未变化，缩容后仍能读取所有旧记录。
#
# 所有业务读写都经网关 http://localhost:8080，不使用 admin-service 的直连端口。
# 请求中的 lostItemId、auditRecordId 都取自本次脚本新建的记录，并贯穿后续核对。
# 脚本会记录原容器 A 的 Docker 容器 ID；不调用 Nacos 管理接口，不删除已有业务数据。
#
# 运行前请先启动完整环境（包括网关、用户服务、失物服务、Nacos、RabbitMQ）：
#   docker compose up -d --build
# 然后：
#   bash scripts/scaling-test.sh
#
# 可用环境变量覆盖：
#   GATEWAY_URL（默认 http://localhost:8080）
#   ADMIN_USERNAME / ADMIN_PASSWORD（默认管理员测试账号）
#   USER_ID（发布失物时使用的用户 ID，默认 1）
#
# 退出码：0 = 全部通过；非 0 = 有失败项或环境未准备完成。

set -u
set -o pipefail

GATEWAY_URL="${GATEWAY_URL:-http://localhost:8080}"
USER_URL="${USER_URL:-http://localhost:8081}"
LOST_URL="${LOST_URL:-http://localhost:8082}"
ADMIN_A_URL="${ADMIN_A_URL:-http://localhost:8083}"
ADMIN_B_URL="${ADMIN_B_URL:-http://localhost:18083}"
ADMIN_USERNAME="${ADMIN_USERNAME:-admin_li}"
ADMIN_PASSWORD="${ADMIN_PASSWORD:-Admin@123}"
USER_ID="${USER_ID:-1}"

PASS=0
FAIL=0
TOKEN=""
STATUS=""
BODY=""
RUN_ID=""
CREATED_LOST_ID=""
CREATED_AUDIT_ID=""
A_CONTAINER_ID=""
B_CONTAINER_ID=""

ok()  { PASS=$((PASS + 1)); echo "  [PASS] $*"; }
bad() { FAIL=$((FAIL + 1)); echo "  [FAIL] $*"; }
die() { bad "$*"; exit 1; }

# 发送 HTTP 请求；结果写入全局 STATUS / BODY。
# 用法：request METHOD URL [DATA] [额外 curl -H 参数...]
request() {
  local method="$1" url="$2" data="${3:-}"
  shift 3
  local args=(-s --max-time 5 -w $'\n%{http_code}' -X "$method" "$url")
  if [ -n "$data" ]; then
    args+=(-H "Content-Type: application/json" -d "$data")
  fi
  local h
  for h in "$@"; do
    [ -n "$h" ] && args+=(-H "$h")
  done
  local out
  out=$(curl "${args[@]}" 2>/dev/null) || { STATUS="000"; BODY=""; return; }
  STATUS=$(printf '%s' "$out" | tail -n1 | tr -d '\r')
  BODY=$(printf '%s' "$out" | sed '$d' | tr -d '\r')
}

json_string() { # $1=json $2=顶层字符串字段名
  printf '%s' "$1" \
    | grep -o "\"$2\"[[:space:]]*:[[:space:]]*\"[^\"]*\"" \
    | head -1 | cut -d'"' -f4
}

json_number() { # $1=json $2=顶层数字字段名
  printf '%s' "$1" \
    | grep -o "\"$2\"[[:space:]]*:[[:space:]]*[0-9][0-9]*" \
    | head -1 | tr -cd '0-9'
}

http_code() { # $1=url
  curl -s --max-time 8 -o /dev/null -w "%{http_code}" "$1" 2>/dev/null || true
}

# 获取 Docker Compose 服务的容器 ID（完整 ID 的第一行）。
compose_container_id() { # $1=compose 服务名
  docker compose ps -q "$1" 2>/dev/null | head -n1 | tr -d '\r'
}

wait_health() { # $1=名称 $2=健康检查 URL
  local name="$1" url="$2"
  local i code
  for i in $(seq 1 45); do
    code=$(http_code "$url")
    if [ "$code" = "200" ]; then
      echo "  [ok] $name 健康检查通过（$url）"
      return 0
    fi
    sleep 2
  done
  echo "  [wait] $name 在 90 秒内未就绪（最后 HTTP $code，$url）" >&2
  return 1
}

# 等待网关能通过 Nacos 发现至少一个 admin-service 实例。
wait_gateway_admin() {
  local i
  for i in $(seq 1 45); do
    request GET "$GATEWAY_URL/api/admin/audits" "" "Authorization: Bearer $TOKEN"
    if [ "$STATUS" = "200" ]; then
      return 0
    fi
    sleep 2
  done
  return 1
}

# 停掉一个实例后，Spring Cloud LoadBalancer 的本地实例缓存可能还要等一段时间才过期。
# 单个请求成功不代表旧实例已从路由缓存中完全移除；这里要求连续多次成功，
# 避免后续写入恰好挑到已经停止的旧实例而超时。
wait_gateway_stable() {
  local need=4 streak=0 i
  for i in $(seq 1 60); do
    request GET "$GATEWAY_URL/api/admin/audits" "" "Authorization: Bearer $TOKEN"
    if [ "$STATUS" = "200" ]; then
      streak=$((streak + 1))
    else
      streak=0
    fi
    if [ "$streak" -ge "$need" ]; then
      echo "  [ok] 网关连续 $need 次成功，旧实例路由缓存已刷新"
      return 0
    fi
    sleep 1
  done
  return 1
}

login_admin() {
  request POST "$GATEWAY_URL/api/auth/login" \
    "{\"username\":\"$ADMIN_USERNAME\",\"password\":\"$ADMIN_PASSWORD\"}"
  TOKEN=$(json_string "$BODY" token)
  if [ "$STATUS" != "200" ] || [ -z "$TOKEN" ]; then
    bad "管理员经网关登录失败：HTTP $STATUS（请检查用户服务和测试账号）"
    return 1
  fi
  ok "管理员经网关登录成功（Token 不输出）"
  return 0
}

# 经网关发布一条新的失物，返回全局 CREATED_LOST_ID。
create_lost_item() { # $1=阶段标记，只使用 ASCII
  local stage="$1"
  local item_name="scaling-${RUN_ID}-${stage}"
  request POST "$GATEWAY_URL/api/lost-items" \
    "{\"itemName\":\"$item_name\",\"feature\":\"scaling-feature\",\"userId\":${USER_ID}}" \
    "Authorization: Bearer $TOKEN"
  if [ "$STATUS" != "200" ]; then
    bad "发布失物失败（阶段 $stage）：HTTP $STATUS，body=$BODY"
    return 1
  fi
  local id
  id=$(json_number "$BODY" id)
  if [ -z "$id" ]; then
    bad "发布失物响应缺少 id（阶段 $stage）：$BODY"
    return 1
  fi
  CREATED_LOST_ID="$id"
  echo "  [new data] 阶段 $stage 新建失物 lostItemId=$id"
  return 0
}

# 经网关为指定失物新建一条审核记录，返回全局 CREATED_AUDIT_ID。
create_audit() { # $1=lostItemId $2=阶段标记
  local lost_id="$1" stage="$2"
  request POST "$GATEWAY_URL/api/admin/audits" \
    "{\"lostItemId\":${lost_id},\"status\":\"APPROVED\"}" \
    "Authorization: Bearer $TOKEN"
  if [ "$STATUS" != "200" ]; then
    bad "新建审核记录失败（阶段 $stage，lostItemId=$lost_id）：HTTP $STATUS，body=$BODY"
    return 1
  fi
  local audit_id got_lost got_status
  audit_id=$(json_number "$BODY" id)
  got_lost=$(json_number "$BODY" lostItemId)
  got_status=$(json_string "$BODY" status)
  if [ -z "$audit_id" ] || [ "$got_lost" != "$lost_id" ] || [ "$got_status" != "APPROVED" ]; then
    bad "新建审核记录返回字段不符合预期（阶段 $stage）：$BODY"
    return 1
  fi
  CREATED_AUDIT_ID="$audit_id"
  echo "  [new data] 阶段 $stage 新建审核记录 auditRecordId=$audit_id，lostItemId=$got_lost，status=$got_status"
  return 0
}

# 经网关按 lostItemId 读取，并核对 id / lostItemId / status；同一组 ID 贯穿核对。
# 停止实例后网关的本地服务列表缓存可能短暂保留旧实例，因此这里带重试，
# 以实例就绪、Nacos 推送和网关刷新后的结果为准。
assert_audit() { # $1=lostItemId $2=auditRecordId $3=阶段说明
  local lost_id="$1" audit_id="$2" label="$3"
  local attempt got_id got_lost got_status last_status last_body
  for attempt in $(seq 1 35); do
    request GET "$GATEWAY_URL/api/admin/audits/$lost_id" "" "Authorization: Bearer $TOKEN"
    last_status="$STATUS"
    last_body="$BODY"
    got_id=$(json_number "$BODY" id)
    got_lost=$(json_number "$BODY" lostItemId)
    got_status=$(json_string "$BODY" status)
    if [ "$STATUS" = "200" ] && [ "$got_id" = "$audit_id" ] \
        && [ "$got_lost" = "$lost_id" ] && [ "$got_status" = "APPROVED" ]; then
      ok "$label：经网关读取成功，id=$got_id，lostItemId=$got_lost，status=$got_status"
      return 0
    fi
    if [ "$attempt" -gt 1 ]; then
      echo "  [wait] $label：网关发现刷新中，第 $attempt 次重试（HTTP $last_status）"
    fi
    sleep 2
  done
  bad "$label：35 次重试后仍失败，HTTP=$last_status，期望 id=$audit_id/lostItemId=$lost_id/status=APPROVED，实际 $last_body"
  return 1
}

has_query_log() { # $1=compose 服务名 $2=INSTANCE_ID $3=lostItemId
  local svc="$1" inst="$2" lost_id="$3"
  docker compose logs --no-color --tail=3000 "$svc" 2>/dev/null \
    | grep -F "instance=$inst 审核查询: lostItemId=$lost_id" >/dev/null
}

has_write_log() { # $1=compose 服务名 $2=INSTANCE_ID $3=lostItemId
  local svc="$1" inst="$2" lost_id="$3"
  docker compose logs --no-color --tail=3000 "$svc" 2>/dev/null \
    | grep -F "instance=$inst 审核写入成功:" \
    | grep -F "lostItemId=$lost_id" >/dev/null
}

query_log_count() { # $1=compose 服务名 $2=INSTANCE_ID $3=lostItemId
  local svc="$1" inst="$2" lost_id="$3"
  docker compose logs --no-color --tail=3000 "$svc" 2>/dev/null \
    | grep -F "instance=$inst 审核查询: lostItemId=$lost_id" \
    | wc -l | tr -d ' '
}

restore_single() {
  docker compose start admin-service >/dev/null 2>&1 || true
  docker compose stop admin-service-b >/dev/null 2>&1 || true
}
trap restore_single EXIT INT TERM

if [ ! -f compose.yaml ]; then
  echo "请在仓库根目录执行：bash scripts/scaling-test.sh" >&2
  exit 2
fi

echo "============================================================"
echo " Week 12：admin-service 应用实例扩容验证"
echo "============================================================"

# ------------------------------------------------------------------
echo "0. 环境检查"
# ------------------------------------------------------------------
if ! command -v docker >/dev/null 2>&1; then
  echo "未找到 docker 命令" >&2
  exit 2
fi
if ! docker info >/dev/null 2>&1; then
  echo "Docker 未运行；请先启动 Docker Desktop" >&2
  exit 2
fi

for entry in \
  "gateway-service:$GATEWAY_URL/api/health" \
  "user-service:$USER_URL/actuator/health" \
  "lost-service:$LOST_URL/actuator/health"; do
  name="${entry%%:*}"
  url="${entry#*:}"
  code=$(http_code "$url")
  if [ "$code" != "200" ]; then
    echo "[FAIL] 前置服务不可用：$name（$url，HTTP $code）" >&2
    echo "请先执行：docker compose up -d --build，等待所有服务就绪后再运行本脚本" >&2
    exit 2
  fi
  ok "前置服务健康：$name"
done

RUN_ID="$(date +%Y%m%d%H%M%S)-${RANDOM}-$$"
echo "  本次运行标识：$RUN_ID（每次运行都会新建失物和审核记录）"

# 先只保留 A，进入“单实例”阶段。
docker compose stop admin-service-b >/dev/null 2>&1 || true
if ! docker compose up -d admin-service >/dev/null 2>&1; then
  echo "[FAIL] 无法启动 admin-service" >&2
  exit 2
fi
if ! wait_health "admin-service A" "$ADMIN_A_URL/actuator/health"; then
  bad "admin-service A 未就绪"
  exit 1
fi
A_CONTAINER_ID="$(compose_container_id admin-service)"
if [ -z "$A_CONTAINER_ID" ]; then
  bad "无法获取原实例 A 的容器 ID"
  exit 1
fi
echo "  [info] 原容器 ID（admin-service A）：$A_CONTAINER_ID"

if ! login_admin; then
  exit 1
fi
if ! wait_gateway_admin; then
  bad "网关在 90 秒内未发现 admin-service，请检查 Nacos 注册与网关发现刷新"
  exit 1
fi
ok "网关已能发现 admin-service"

# ------------------------------------------------------------------
echo "1. 单实例阶段（只运行 admin-service A）"
# ------------------------------------------------------------------
if ! create_lost_item "single"; then exit 1; fi
LOST1="$CREATED_LOST_ID"
if ! create_audit "$LOST1" "single"; then exit 1; fi
AUDIT1="$CREATED_AUDIT_ID"
if ! assert_audit "$LOST1" "$AUDIT1" "单实例读取"; then exit 1; fi
if has_write_log "admin-service" "admin-service-1" "$LOST1"; then
  ok "实例 A 日志确认处理了本次审核写入（lostItemId=$LOST1）"
else
  bad "未在 admin-service A 日志中看到本次审核写入（lostItemId=$LOST1）"
fi
if has_query_log "admin-service" "admin-service-1" "$LOST1"; then
  ok "实例 A 日志确认处理了本次审核读取（lostItemId=$LOST1）"
else
  bad "未在 admin-service A 日志中看到本次审核读取（lostItemId=$LOST1）"
fi
A_QUERY_BEFORE_B=$(query_log_count "admin-service" "admin-service-1" "$LOST1")

# ------------------------------------------------------------------
echo "2. 双实例阶段（启动 admin-service-b，与 A 共同注册为 admin-service）"
# ------------------------------------------------------------------
if ! docker compose up -d admin-service-b >/dev/null 2>&1; then
  bad "无法启动 admin-service-b"
  exit 1
fi
if ! wait_health "admin-service B" "$ADMIN_B_URL/actuator/health"; then
  bad "admin-service-b 容器已启动但健康检查未通过"
  exit 1
fi
B_CONTAINER_ID="$(compose_container_id admin-service-b)"
if [ -n "$B_CONTAINER_ID" ]; then
  echo "  [info] 新实例容器 ID（admin-service-b）：$B_CONTAINER_ID"
fi

# 给 Nacos 注册和网关路由刷新留出时间；用例等待 A、B 都实际处理一次对扩容前数据的读取。
both_served=no
for i in $(seq 1 45); do
  request GET "$GATEWAY_URL/api/admin/audits/$LOST1" "" "Authorization: Bearer $TOKEN"
  if [ "$STATUS" = "200" ] \
      && has_query_log "admin-service-b" "admin-service-b-1" "$LOST1" \
      && [ "$(query_log_count "admin-service" "admin-service-1" "$LOST1")" -gt "$A_QUERY_BEFORE_B" ]; then
    both_served=yes
    break
  fi
  sleep 2
done
if [ "$both_served" = "yes" ]; then
  ok "双实例均处理过扩容前记录的读取：A=admin-service-1，B=admin-service-b-1（lostItemId=$LOST1）"
else
  bad "B 启动后 90 秒内未同时看到 A/B 处理扩容前记录的读取；请检查 Nacos 注册、网关路由和 B 健康状态"
fi

# 在双实例阶段新建另一条记录，用同一组 ID 核对两个实例都能读取。
if ! create_lost_item "dual"; then exit 1; fi
LOST2="$CREATED_LOST_ID"
if ! create_audit "$LOST2" "dual"; then exit 1; fi
AUDIT2="$CREATED_AUDIT_ID"
if ! assert_audit "$LOST2" "$AUDIT2" "双实例读取"; then exit 1; fi

dual_ok=no
for i in $(seq 1 30); do
  request GET "$GATEWAY_URL/api/admin/audits/$LOST2" "" "Authorization: Bearer $TOKEN"
  sleep 1
  if has_query_log "admin-service" "admin-service-1" "$LOST2" \
      && has_query_log "admin-service-b" "admin-service-b-1" "$LOST2"; then
    dual_ok=yes
    break
  fi
done
if [ "$dual_ok" = "yes" ]; then
  ok "双实例均处理过同一记录的读取：A=admin-service-1，B=admin-service-b-1（lostItemId=$LOST2）"
else
  bad "双实例日志未同时出现本次读取（lostItemId=$LOST2）；请检查网关负载均衡与 Nacos 实例列表"
fi

# ------------------------------------------------------------------
echo "3. 停掉原实例（仅保留 admin-service-b）"
# ------------------------------------------------------------------
docker compose stop admin-service >/dev/null 2>&1 || true
if ! wait_health "admin-service B" "$ADMIN_B_URL/actuator/health"; then
  bad "停掉 A 后 B 健康检查失败"
  exit 1
fi
if ! wait_gateway_stable; then
  bad "停掉 A 后网关路由未稳定到 B，请检查 Nacos 与网关发现刷新"
  exit 1
fi
ok "原实例 A 已停止，网关仍能通过 B 访问 admin-service"

if ! assert_audit "$LOST1" "$AUDIT1" "停掉 A 后读取旧记录 1"; then exit 1; fi
if ! assert_audit "$LOST2" "$AUDIT2" "停掉 A 后读取旧记录 2"; then exit 1; fi

if ! create_lost_item "only-b"; then exit 1; fi
LOST3="$CREATED_LOST_ID"
if ! create_audit "$LOST3" "only-b"; then exit 1; fi
AUDIT3="$CREATED_AUDIT_ID"
if ! assert_audit "$LOST3" "$AUDIT3" "停掉 A 后通过 B 写入并读取新记录"; then exit 1; fi

if has_write_log "admin-service-b" "admin-service-b-1" "$LOST3"; then
  ok "实例 B 日志确认处理了停掉 A 后的审核写入（lostItemId=$LOST3）"
else
  bad "未在 admin-service B 日志中看到停掉 A 后的审核写入（lostItemId=$LOST3）"
fi

# ------------------------------------------------------------------
echo "4. 恢复单实例（重启 A、停止 B）"
# ------------------------------------------------------------------
if ! docker compose start admin-service >/dev/null 2>&1; then
  if ! docker compose up -d admin-service >/dev/null 2>&1; then
    bad "无法恢复 admin-service A"
    exit 1
  fi
fi
if ! wait_health "admin-service A" "$ADMIN_A_URL/actuator/health"; then
  bad "恢复阶段 A 健康检查失败"
  exit 1
fi
CURRENT_A_ID="$(compose_container_id admin-service)"
if [ -n "$A_CONTAINER_ID" ] && [ "$CURRENT_A_ID" = "$A_CONTAINER_ID" ]; then
  ok "恢复的是原实例 A 容器（容器 ID 未变化）"
else
  bad "恢复后的 A 容器 ID 与扩容前不一致（原：$A_CONTAINER_ID，当前：$CURRENT_A_ID）"
fi
docker compose stop admin-service-b >/dev/null 2>&1 || true
if ! wait_gateway_stable; then
  bad "缩容后网关路由未稳定到 A，请检查 Nacos 与网关发现刷新"
  exit 1
fi
ok "已恢复单实例：A 运行，B 停止"

if ! assert_audit "$LOST1" "$AUDIT1" "缩容后读取旧记录 1"; then exit 1; fi
if ! assert_audit "$LOST2" "$AUDIT2" "缩容后读取旧记录 2"; then exit 1; fi
if ! assert_audit "$LOST3" "$AUDIT3" "缩容后读取旧记录 3"; then exit 1; fi

if docker compose ps --status running --services 2>/dev/null | grep -qx "admin-service-b"; then
  bad "缩容后 admin-service-b 仍在运行"
else
  ok "缩容后 admin-service-b 未运行"
fi

echo "============================================================"
echo " 结果：PASS=$PASS  FAIL=$FAIL"
echo " 本次新建记录：lostItemId=$LOST1/$LOST2/$LOST3，auditRecordId=$AUDIT1/$AUDIT2/$AUDIT3"
echo " 原容器 ID（admin-service A）：$A_CONTAINER_ID"
echo " 新实例容器 ID（admin-service-b）：$B_CONTAINER_ID"
echo "============================================================"

if [ "$FAIL" -gt 0 ]; then
  echo "扩容验证未通过" >&2
  exit 1
fi

echo "扩容验证全部通过"
exit 0
