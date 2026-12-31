#!/usr/bin/env bash
# 备份的前置准备（评审 Z12，阶段 0 第 0-2 项），可重复执行：
#   1. 对象存储增加备份账号 basira-backup：只能读写桶 basira-backup（数据库备份）；
#      账号写入 s3-auth（BACKUP_ACCESS_KEY / BACKUP_SECRET_KEY）和 s3-backup（CloudNativePG 用的 ACCESS_KEY_ID / ACCESS_SECRET_KEY）。
#      账号或权限有变化时重启对象存储（几秒钟不可用）；已存在的账号只更新权限，不换密钥。
#   2. 创建桶 basira-backup。
# 密钥只存在于集群中，不打印。之后执行：kubectl apply -f deploy/infra/postgres.yaml -f deploy/infra/backup.yaml
#
#   NS=basira-infra deploy/infra/backup-setup.sh
set -euo pipefail
NS=${NS:-basira-infra}
rand() { head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32; }

# 备份账号只用于数据库备份：只能读写桶 basira-backup。
# 对象存储镜像（backup.yaml）用 s3-auth 中的管理账号只读：SeaweedFS 3.97 中只有按桶授予的 Read、List 而没有 Write 时，
# 列桶返回 403（2026-12-26 实测），备份账号无法只读其他桶
ACTIONS='["Read:basira-backup", "List:basira-backup", "Write:basira-backup"]'

CUR=$(kubectl -n "$NS" get secret s3-auth -o jsonpath='{.data.s3\.json}' | base64 -d)
AK=$(kubectl -n "$NS" get secret s3-auth -o jsonpath='{.data.BACKUP_ACCESS_KEY}' | base64 -d)
SK=$(kubectl -n "$NS" get secret s3-auth -o jsonpath='{.data.BACKUP_SECRET_KEY}' | base64 -d)
NEW_KEY=0
if [ -z "$AK" ] || [ -z "$SK" ]; then AK=$(rand | head -c 20); SK=$(rand); NEW_KEY=1; fi
CONFIG=$(printf '%s' "$CUR" | AK="$AK" SK="$SK" ACTIONS="$ACTIONS" python3 -c '
import json, os, sys
d = json.load(sys.stdin)
d["identities"] = [i for i in d["identities"] if i.get("name") != "basira-backup"]
d["identities"].append({"name": "basira-backup", "credentials": [{"accessKey": os.environ["AK"], "secretKey": os.environ["SK"]}],
                        "actions": json.loads(os.environ["ACTIONS"])})
print(json.dumps(d))')
if [ "$NEW_KEY" = 1 ] || ! printf '%s' "$CUR" | CONFIG="$CONFIG" python3 -c '
import json, os, sys
key = lambda d: sorted(json.dumps(i, sort_keys=True) for i in d["identities"])
sys.exit(0 if key(json.load(sys.stdin)) == key(json.loads(os.environ["CONFIG"])) else 1)'; then
  kubectl -n "$NS" patch secret s3-auth --type merge -p "$(CONFIG="$CONFIG" AK="$AK" SK="$SK" python3 -c '
import base64, json, os
b = lambda s: base64.b64encode(s.encode()).decode()
print(json.dumps({"data": {"s3.json": b(os.environ["CONFIG"]), "BACKUP_ACCESS_KEY": b(os.environ["AK"]), "BACKUP_SECRET_KEY": b(os.environ["SK"])}}))')" >/dev/null
  if [ "$NEW_KEY" = 1 ]; then
    kubectl -n "$NS" delete secret s3-backup --ignore-not-found >/dev/null
    kubectl -n "$NS" create secret generic s3-backup --from-literal=ACCESS_KEY_ID="$AK" --from-literal=ACCESS_SECRET_KEY="$SK" >/dev/null
  fi
  echo "backup account updated; restarting object storage"
  kubectl -n "$NS" rollout restart statefulset/basira-s3 >/dev/null
  kubectl -n "$NS" rollout status statefulset/basira-s3 --timeout=300s
fi

until kubectl -n "$NS" exec basira-s3-0 -- sh -c 'echo cluster.check | timeout 20 weed shell -master=localhost:9333 -filer=localhost:8888' >/dev/null 2>&1; do sleep 5; done
if ! kubectl -n "$NS" exec basira-s3-0 -- sh -c 'echo s3.bucket.list | weed shell -master=localhost:9333 -filer=localhost:8888' 2>/dev/null | grep -qw basira-backup; then
  kubectl -n "$NS" exec basira-s3-0 -- sh -c 'echo "s3.bucket.create -name basira-backup" | weed shell -master=localhost:9333 -filer=localhost:8888' >/dev/null
  echo "created bucket basira-backup"
fi
echo "backup setup ok"
