#!/usr/bin/env bash
# 数据库恢复演练（评审 Z12，阶段 0 第 0-2 项）：从对象存储中的备份（基础备份 + WAL）恢复出一个临时集群，
# 逐表核对行数，记录恢复用时，然后删除临时集群（KEEP=1 时保留）。不影响正在运行的集群。
#
#   CLUSTER=basira-pg deploy/infra/pg-restore-drill.sh            # 恢复到最新
#   CLUSTER=basira-pg TARGET_TIME="2026-12-25 10:00:00+00" ...    # 恢复到指定时刻（时间点恢复）
#
# 正式恢复（替换故障集群）用同样的 bootstrap.recovery 写法新建集群，再把应用的数据库地址指向新集群，见《部署与运维设计》备份恢复一节。
set -euo pipefail
NS=${NS:-basira-infra}
CLUSTER=${CLUSTER:-basira-pg}
DRILL="${CLUSTER}-drill"
IMAGE=$(kubectl -n "$NS" get cluster "$CLUSTER" -o jsonpath='{.spec.imageName}')
TARGET=""
[[ -n "${TARGET_TIME:-}" ]] && TARGET="      recoveryTarget: { targetTime: \"$TARGET_TIME\" }"

kubectl -n "$NS" delete cluster "$DRILL" --ignore-not-found --wait=true >/dev/null
start=$(date +%s)
cat <<YAML | kubectl apply -f - >/dev/null
apiVersion: postgresql.cnpg.io/v1
kind: Cluster
metadata: { name: $DRILL, namespace: $NS, labels: { basira.io/purpose: restore-drill } }
spec:
  instances: 1
  imageName: $IMAGE
  storage: { size: 50Gi }
  resources: { requests: { cpu: "1", memory: 2Gi }, limits: { cpu: "4", memory: 4Gi } }
  # 不配置 backup：临时集群不能往原集群的备份路径写 WAL
  bootstrap:
    recovery:
      source: origin
$TARGET
  externalClusters:
    - name: origin
      barmanObjectStore:
        serverName: $CLUSTER
        destinationPath: s3://basira-backup/pg
        endpointURL: http://basira-s3.basira-infra:8333
        s3Credentials:
          accessKeyId: { name: s3-backup, key: ACCESS_KEY_ID }
          secretAccessKey: { name: s3-backup, key: ACCESS_SECRET_KEY }
        wal: { compression: gzip, maxParallel: 4 }
YAML
echo "restoring $CLUSTER -> $DRILL ..."
kubectl -n "$NS" wait --for=condition=Ready "cluster/$DRILL" --timeout=30m >/dev/null
took=$(( $(date +%s) - start ))
echo "restored in ${took}s"

COUNT_SQL="SELECT table_name || '=' || (xpath('/row/c/text()', query_to_xml(format('SELECT count(*) AS c FROM %I.%I', table_schema, table_name), false, true, '')))[1]::text
FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE' ORDER BY 1"
q() { kubectl -n "$NS" exec "$1" -c postgres -- psql -At -d "$2" -c "$3" < /dev/null; }
dbs=$(q "${CLUSTER}-1" postgres "SELECT datname FROM pg_database WHERE datname LIKE 'basira_%' ORDER BY 1")
status=0
for db in $dbs; do
  live=$(q "${CLUSTER}-1" "$db" "$COUNT_SQL")
  restored=$(q "${DRILL}-1" "$db" "$COUNT_SQL")
  lt=$(echo "$live" | awk -F= '{s+=$2} END {print s+0}'); rt=$(echo "$restored" | awk -F= '{s+=$2} END {print s+0}')
  ln=$(echo "$live" | grep -c . || true); rn=$(echo "$restored" | grep -c . || true)
  diffs=$(diff <(echo "$live") <(echo "$restored") | grep '^>' | sed 's/^> //' | tr '\n' ' ' || true)
  echo "$db: tables live=$ln restored=$rn; rows live=$lt restored=$rt${diffs:+; differing (restored side): $diffs}"
  [[ "$ln" == "$rn" ]] || status=1
done
if [[ "${KEEP:-0}" != "1" ]]; then
  kubectl -n "$NS" delete cluster "$DRILL" --wait=false >/dev/null
  echo "drill cluster deleted"
fi
[[ $status -eq 0 ]] && echo "DRILL_OK (${took}s)" || { echo "DRILL_TABLE_MISMATCH"; exit 1; }
