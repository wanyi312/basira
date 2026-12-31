#!/usr/bin/env bash
# 审计事件的发送方签名密钥（评审 Z18，2026-12-26）：Secret basira-audit-signing，每个服务一个键（basira-<服务>），
# 各服务只注入自己的密钥（Helm auditSigning），审计服务挂载全部密钥校验。已存在时不覆盖（轮换：删除后重新执行，再重启全部服务）。
# 密钥不输出到终端。
set -euo pipefail
APP=${APP_NS:-basira-app}
SECRET=${SECRET:-basira-audit-signing}
if kubectl -n "$APP" get secret "$SECRET" >/dev/null 2>&1; then
  echo "$SECRET already exists in $APP"; exit 0
fi
args=()
for s in basira-gateway basira-iam basira-biz basira-data basira-source basira-model basira-ntf basira-audit; do
  args+=(--from-literal="$s=$(head -c 32 /dev/urandom | base64 | tr -d '\n')")
done
kubectl -n "$APP" create secret generic "$SECRET" "${args[@]}" >/dev/null
echo "created $SECRET with $(( ${#args[@]} )) keys"
