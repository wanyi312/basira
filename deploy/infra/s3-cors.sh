#!/usr/bin/env bash
# 给 basira-raw 设置跨域规则：浏览器从工作台、管理台的来源直接 PUT/GET 预签名地址（文件来源与页面不同源）。
# 用法：bash s3-cors.sh https://工作台来源 https://管理台来源
# 访问密钥只在集群内传递，不输出。重复执行会覆盖原规则。
set -euo pipefail
[ $# -ge 1 ] || { echo "usage: $0 <origin>..." >&2; exit 1; }
NS=basira-infra
origins=$(printf '"%s",' "$@"); origins="[${origins%,}]"
CORS="{\"CORSRules\":[{\"AllowedOrigins\":$origins,\"AllowedMethods\":[\"GET\",\"PUT\",\"HEAD\"],\"AllowedHeaders\":[\"*\"],\"ExposeHeaders\":[\"ETag\",\"Content-Length\",\"Content-Type\"],\"MaxAgeSeconds\":600}]}"
AK=$(kubectl -n $NS get secret s3-auth -o jsonpath='{.data.ADMIN_ACCESS_KEY}' | base64 -d)
SK=$(kubectl -n $NS get secret s3-auth -o jsonpath='{.data.ADMIN_SECRET_KEY}' | base64 -d)
kubectl -n $NS delete pod s3-cors --ignore-not-found >/dev/null
kubectl -n $NS run s3-cors --image=docker.io/amazon/aws-cli:2.27.50 --restart=Never \
  --env=AWS_ACCESS_KEY_ID="$AK" --env=AWS_SECRET_ACCESS_KEY="$SK" --env=AWS_DEFAULT_REGION=us-east-1 \
  --command -- aws --endpoint-url http://basira-s3:8333 s3api put-bucket-cors --bucket basira-raw --cors-configuration "$CORS" >/dev/null
kubectl -n $NS wait --for=jsonpath='{.status.phase}'=Succeeded pod/s3-cors --timeout=300s >/dev/null && echo "CORS set for basira-raw: $origins"
kubectl -n $NS delete pod s3-cors --wait=false >/dev/null
