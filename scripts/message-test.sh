#!/usr/bin/env bash
#
# 第十一周“测试”小题入口：
# 直接复用仓库里的 RabbitMQ 端到端验证脚本，检查异步流程是否完整。
#
# 用法：
#   bash scripts/message-test.sh
#
# 验证内容：
#   - RabbitMQ 管理端和队列可用
#   - lost-service 发布失物后发送事件
#   - admin-service 消费事件并异步创建 audit_tasks
#   - 非法事件进入死信队列

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

exec bash "$SCRIPT_DIR/rabbitmq-test.sh" "$@"
