#!/usr/bin/env bash
# 生成应用（命名空间 basira-app）的 Secret：数据库账号、中间件密码、各服务的服务凭据、IAM 签名私钥和字段加密密钥、
# 审计锚点签名密钥（Ed25519）、声纹加密密钥。中间件密码从 basira-infra 中由 gen-secrets.sh 生成的 Secret 读取。
#
#   deploy/infra/gen-app-secrets.sh            # 已存在的 Secret 不覆盖（密钥不能随意更换：签名私钥、字段密钥、声纹密钥换掉后旧数据不可用）
#
# 密钥在一个临时容器中生成（需要 docker 和能拉取 python 镜像；PY_IMAGE、PIP_INDEX 可改），只写入 /dev/shm 的临时目录，完成后删除。
# 服务凭据的哈希写入 Secret basira-iam-service-clients（SQL），由 iam-service-clients Job 在账号权限服务建表后写入数据库。
set -euo pipefail
INFRA=${INFRA_NS:-basira-infra}
APP=${APP_NS:-basira-app}
PY_IMAGE=${PY_IMAGE:-docker.m.daocloud.io/library/python:3.12-slim}
PIP_INDEX=${PIP_INDEX:-https://repo.huaweicloud.com/repository/pypi/simple}
PG_RW=${PG_RW:-basira-pg-rw.$INFRA}
PG_AUDIT_RW=${PG_AUDIT_RW:-basira-pg-audit-rw.$INFRA}

kubectl get namespace "$APP" >/dev/null 2>&1 || kubectl create namespace "$APP" >/dev/null
exists() { kubectl -n "$APP" get secret "$1" >/dev/null 2>&1; }
infra() { kubectl -n "$INFRA" get secret "$1" -o "jsonpath={.data.$2}" | base64 -d; }
pg() { infra "pg-role-${1//_/-}" password; }

# 服务客户端及其权限点（服务身份）。来源：各服务设计文档“服务身份需要的权限点”
declare -A CLIENTS=(
  [basira-source]="data.raw:write data.public:write data.content:read"
  [basira-model]="data.machine:write data.public:write data.content:read"
  [basira-biz]="data.graph:write data.graph:promote data.public:write data.content:read data.asset:archive data.asset:correct data.transcript:write"
  [basira-data]="me.model:invoke"
  [basira-ntf]=""
  [basira-audit]=""
  [basira-worker]="me.worker:execute data.content:read"
)

if exists basira-iam && exists basira-iam-service-clients; then
  echo "app secrets already exist in $APP (delete them first to regenerate)"; exit 0
fi

W=$(mktemp -d /dev/shm/basira-keys.XXXXXX)
trap 'rm -rf "$W"' EXIT
chmod 700 "$W"
printf '%s\n' "${!CLIENTS[@]}" > "$W/clients"

docker run --rm --runtime runc -v "$W:/k" "$PY_IMAGE" sh -c "
pip install -q --disable-pip-version-check -i $PIP_INDEX cryptography bcrypt >/dev/null 2>&1
python - <<'PY'
import base64, json, os, secrets, bcrypt
from cryptography.hazmat.primitives.asymmetric import rsa, ed25519
from cryptography.hazmat.primitives import serialization as s
def b64u(n):
    b = n.to_bytes((n.bit_length() + 7) // 8, 'big')
    return base64.urlsafe_b64encode(b).rstrip(b'=').decode()
k = rsa.generate_private_key(public_exponent=65537, key_size=2048)
pn, pv = k.public_key().public_numbers(), k.private_numbers()
kid = 'basira-' + secrets.token_hex(4)
jwk = {'kty': 'RSA', 'kid': kid, 'alg': 'RS256', 'use': 'sig', 'n': b64u(pn.n), 'e': b64u(pn.e), 'd': b64u(pv.d),
       'p': b64u(pv.p), 'q': b64u(pv.q), 'dp': b64u(pv.dmp1), 'dq': b64u(pv.dmq1), 'qi': b64u(pv.iqmp)}
open('/k/signing.json', 'w').write(json.dumps(jwk))
open('/k/field_keys', 'w').write('1:' + base64.b64encode(os.urandom(32)).decode())
open('/k/voiceprint_key', 'w').write(base64.b64encode(os.urandom(32)).decode())
e = ed25519.Ed25519PrivateKey.generate()
open('/k/anchor_private.pem', 'wb').write(e.private_bytes(s.Encoding.PEM, s.PrivateFormat.PKCS8, s.NoEncryption()))
open('/k/anchor_public.pem', 'wb').write(e.public_key().public_bytes(s.Encoding.PEM, s.PublicFormat.SubjectPublicKeyInfo))
for c in open('/k/clients').read().split():
    sec = secrets.token_urlsafe(32)
    open(f'/k/client_{c}', 'w').write(sec)
    open(f'/k/hash_{c}', 'w').write(bcrypt.hashpw(sec.encode(), bcrypt.gensalt(10)).decode())
PY"
[ -s "$W/signing.json" ] || { echo "key generation failed" >&2; exit 1; }

# 服务凭据 SQL（只含哈希）
{
  echo "BEGIN;"
  for c in "${!CLIENTS[@]}"; do
    perms=""
    for p in ${CLIENTS[$c]}; do perms="$perms${perms:+,}\"$p\""; done
    echo "INSERT INTO iam_service_client (id, secret_hash, permissions, status) VALUES ('$c', '$(cat "$W/hash_$c")', '{$perms}', 'ACTIVE')"
    # 已存在时不覆盖密钥和状态（管理台可能已轮换或停用），只补上缺少的默认权限点（2026-12-17 起服务凭据由管理台维护）
    echo "  ON CONFLICT (id) DO UPDATE SET permissions = ARRAY(SELECT DISTINCT unnest(iam_service_client.permissions || EXCLUDED.permissions) ORDER BY 1);"
  done
  echo "COMMIT;"
} > "$W/service_clients.sql"

REDIS_PW=$(infra redis-auth password)
mk() { # name args...
  kubectl -n "$APP" delete secret "$1" --ignore-not-found >/dev/null
  kubectl -n "$APP" create secret generic "$1" "${@:2}" >/dev/null
  echo "created $1"
}
db() { # 前缀 服务名 主机
  local P=$1 s=$2 h=$3
  echo "--from-literal=${P}_DB_URL=jdbc:postgresql://$h:5432/basira_$s"
  echo "--from-literal=${P}_DB_USER=basira_${s}_app"
  echo "--from-literal=${P}_DB_PASSWORD=$(pg basira_${s}_app)"
  echo "--from-literal=${P}_DB_OWNER=basira_$s"
  echo "--from-literal=${P}_DB_OWNER_PASSWORD=$(pg basira_$s)"
}
redis="--from-literal=REDIS_PASSWORD=$REDIS_PW"

mk basira-gateway $redis
mk basira-iam --from-literal=IAM_DB_URL="jdbc:postgresql://$PG_RW:5432/basira_iam" --from-literal=IAM_DB_USER=basira_iam \
  --from-literal=IAM_DB_PASSWORD="$(pg basira_iam)" --from-file=IAM_FIELD_KEYS="$W/field_keys" $redis
mk basira-iam-signing --from-file=signing.pem="$W/signing.json"
mk basira-iam-service-clients --from-file=service_clients.sql="$W/service_clients.sql"
mk basira-biz $(db BIZ biz "$PG_RW") --from-file=BIZ_IAM_CLIENT_SECRET="$W/client_basira-biz" $redis
mk basira-ntf $(db NTF ntf "$PG_RW") --from-file=NTF_IAM_CLIENT_SECRET="$W/client_basira-ntf" $redis
mk basira-source $(db SOURCE source "$PG_RW") --from-file=SOURCE_IAM_CLIENT_SECRET="$W/client_basira-source" $redis
mk basira-model $(db MODEL model "$PG_RW") --from-file=MODEL_IAM_CLIENT_SECRET="$W/client_basira-model" \
  --from-file=MODEL_VOICEPRINT_KEY="$W/voiceprint_key" $redis
mk basira-data $(db DATA data "$PG_RW") --from-file=DATA_IAM_CLIENT_SECRET="$W/client_basira-data" $redis \
  --from-literal=MINIO_ACCESS_KEY="$(infra s3-auth DATA_ACCESS_KEY)" --from-literal=MINIO_SECRET_KEY="$(infra s3-auth DATA_SECRET_KEY)"
mk basira-audit $(db AUDIT audit "$PG_AUDIT_RW") --from-file=AUDIT_IAM_CLIENT_SECRET="$W/client_basira-audit" $redis \
  --from-literal=MINIO_ACCESS_KEY="$(infra s3-auth AUDIT_ACCESS_KEY)" --from-literal=MINIO_SECRET_KEY="$(infra s3-auth AUDIT_SECRET_KEY)"
# 外部工作节点（Python 等，部署在模型服务器上）的服务凭据
mk basira-worker --from-file=WORKER_CLIENT_SECRET="$W/client_basira-worker"
mk basira-audit-anchor --from-file=private.pem="$W/anchor_private.pem" --from-file=public.pem="$W/anchor_public.pem"
# 以文件挂载的中间件凭据（user:password）
mk basira-es-credentials --from-literal=credentials="$(infra es-auth credentials)"
mk basira-neo4j-credentials --from-literal=credentials="$(infra neo4j-auth credentials)"
# 信源凭据、模型提供方凭据：先建空的，接入外部服务时由管理员加入文件
exists basira-source-credentials || mk basira-source-credentials
exists basira-model-credentials || mk basira-model-credentials
echo "app secrets ok in $APP"
