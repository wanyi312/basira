#!/usr/bin/env bash
# 把 Strimzi 生成的 Kafka 账号密码（basira-infra/<账号>）复制到应用命名空间（basira-app/kafka-<账号>），
# 供 Helm 的 kafka.sasl.enabled 使用。先 kubectl apply -f deploy/infra/kafka.yaml -f deploy/infra/kafka-users.yaml，
# 等账号就绪（kubectl -n basira-infra get kafkauser）后执行。重复执行安全（覆盖）。
set -euo pipefail
INFRA=${INFRA_NS:-basira-infra}
APP=${APP_NS:-basira-app}
for u in basira-gateway basira-iam basira-biz basira-data basira-source basira-model basira-ntf basira-audit basira-worker; do
  for i in $(seq 1 30); do kubectl -n "$INFRA" get secret "$u" >/dev/null 2>&1 && break; sleep 5; done
  pw=$(kubectl -n "$INFRA" get secret "$u" -o jsonpath='{.data.password}' | base64 -d)
  kubectl -n "$APP" create secret generic "kafka-$u" --from-literal=password="$pw" --dry-run=client -o yaml \
    | kubectl apply -f - >/dev/null
  echo "copied kafka-$u"
done
