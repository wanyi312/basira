#!/usr/bin/env bash
# 运维告警的共享令牌（评审 Z58）：Alertmanager（basira-infra）调用通知交付服务（basira-app）的 /internal/ops-alerts 时使用。
# 两个命名空间各一份同值的 Secret ops-alert-token（键 token）；已存在时不覆盖。令牌不打印。
#   deploy/infra/monitoring-setup.sh && kubectl apply -f deploy/infra/monitoring.yaml
set -euo pipefail
if kubectl -n basira-infra get secret ops-alert-token >/dev/null 2>&1; then
  T=$(kubectl -n basira-infra get secret ops-alert-token -o jsonpath='{.data.token}' | base64 -d)
else
  T=$(head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 40)
  kubectl -n basira-infra create secret generic ops-alert-token --from-literal=token="$T" >/dev/null
  echo "created basira-infra/ops-alert-token"
fi
if ! kubectl -n basira-app get secret ops-alert-token >/dev/null 2>&1; then
  kubectl -n basira-app create secret generic ops-alert-token --from-literal=token="$T" >/dev/null
  echo "created basira-app/ops-alert-token"
fi
echo "monitoring setup ok"
