#!/usr/bin/env bash
# 生成中间件的账号密码（随机），写成 Kubernetes Secret。已存在的 Secret 不覆盖（重复执行安全）。
# 密码只存在于集群中，不写入仓库、不打印。应用的 Secret（basira-<服务>）由 gen-app-secrets.sh 从这些 Secret 生成。
#
#   NS=basira-infra deploy/infra/gen-secrets.sh
set -euo pipefail
NS=${NS:-basira-infra}

rand() { head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32; }

exists() { kubectl -n "$NS" get secret "$1" >/dev/null 2>&1; }

# CloudNativePG 托管角色用 basic-auth 类型的 Secret（username / password）
role() {
  local name="pg-role-${1//_/-}"
  exists "$name" && return 0
  kubectl -n "$NS" create secret generic "$name" --type=kubernetes.io/basic-auth \
    --from-literal=username="$1" --from-literal=password="$(rand)" >/dev/null
  kubectl -n "$NS" label secret "$name" cnpg.io/reload=true >/dev/null
  echo "created $name"
}

kubectl get namespace "$NS" >/dev/null 2>&1 || kubectl create namespace "$NS" >/dev/null

# 每个服务一个数据库：所有者账号（迁移用，拥有表）+ 应用账号（运行时用，受行级安全约束）。账号权限服务只有一个账号。
role basira_iam
for s in biz ntf model source data audit; do
  role "basira_$s"
  role "basira_${s}_app"
done

simple() { # name key value
  exists "$1" && return 0
  kubectl -n "$NS" create secret generic "$1" "${@:2}" >/dev/null
  echo "created $1"
}

simple redis-auth --from-literal=password="$(rand)"
# 对象存储（SeaweedFS S3）：管理账号 + 每个服务一个账号，只能访问自己的桶（2026-12-16 用 SeaweedFS 代替 MinIO）
if ! exists s3-auth; then
  ADMIN_AK=basira-admin; ADMIN_SK=$(rand)
  DATA_AK=$(rand | head -c 20); DATA_SK=$(rand)
  AUDIT_AK=$(rand | head -c 20); AUDIT_SK=$(rand)
  BACKUP_AK=$(rand | head -c 20); BACKUP_SK=$(rand)
  CONFIG=$(cat <<JSON
{"identities": [
  {"name": "admin", "credentials": [{"accessKey": "$ADMIN_AK", "secretKey": "$ADMIN_SK"}], "actions": ["Admin", "Read", "Write", "List", "Tagging"]},
  {"name": "basira-data", "credentials": [{"accessKey": "$DATA_AK", "secretKey": "$DATA_SK"}],
   "actions": ["Read:basira-raw", "Write:basira-raw", "List:basira-raw"]},
  {"name": "basira-audit", "credentials": [{"accessKey": "$AUDIT_AK", "secretKey": "$AUDIT_SK"}],
   "actions": ["Read:basira-audit-export", "Write:basira-audit-export", "List:basira-audit-export",
               "Read:basira-audit-anchor", "Write:basira-audit-anchor", "List:basira-audit-anchor",
               "Read:basira-audit-archive", "Write:basira-audit-archive", "List:basira-audit-archive"]},
  {"name": "basira-backup", "credentials": [{"accessKey": "$BACKUP_AK", "secretKey": "$BACKUP_SK"}],
   "actions": ["Read:basira-backup", "List:basira-backup", "Write:basira-backup"]}
]}
JSON
)
  kubectl -n "$NS" create secret generic s3-auth \
    --from-literal=s3.json="$CONFIG" \
    --from-literal=ADMIN_ACCESS_KEY="$ADMIN_AK" --from-literal=ADMIN_SECRET_KEY="$ADMIN_SK" \
    --from-literal=DATA_ACCESS_KEY="$DATA_AK" --from-literal=DATA_SECRET_KEY="$DATA_SK" \
    --from-literal=AUDIT_ACCESS_KEY="$AUDIT_AK" --from-literal=AUDIT_SECRET_KEY="$AUDIT_SK" \
    --from-literal=BACKUP_ACCESS_KEY="$BACKUP_AK" --from-literal=BACKUP_SECRET_KEY="$BACKUP_SK" >/dev/null
  # 备份账号（评审 Z12）：CloudNativePG 的 barmanObjectStore 和对象存储镜像使用
  kubectl -n "$NS" create secret generic s3-backup \
    --from-literal=ACCESS_KEY_ID="$BACKUP_AK" --from-literal=ACCESS_SECRET_KEY="$BACKUP_SK" >/dev/null
  echo "created s3-auth"
fi
ES_PW=$(rand)
simple es-auth --from-literal=ELASTIC_PASSWORD="$ES_PW" --from-literal=credentials="elastic:$ES_PW"
NEO_PW=$(rand)
simple neo4j-auth --from-literal=NEO4J_AUTH="neo4j/$NEO_PW" --from-literal=credentials="neo4j:$NEO_PW"
echo "secrets ok in $NS"
