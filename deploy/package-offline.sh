#!/usr/bin/env bash
# 生成离线安装包中的镜像部分（部署与运维设计 4.2）：本项目镜像 + 第三方镜像，保存为 OCI 归档，带多架构清单。
#
#   REGISTRY=harbor.example/basira TAG=1.0.0-a1b2c3d deploy/package-offline.sh out/
#
# 环境变量：
#   PLATFORMS  默认 linux/amd64,linux/arm64（两种都带，包大约是单架构的两倍）；
#              现场只有一种架构时可以只写一个，例如 PLATFORMS=linux/arm64，包只含该架构
#   BASE_TAG   自建基础镜像标签（默认 1）
#
# 需要 skopeo。归档按镜像分文件，便于增量更新；images.txt 记录每个归档对应的镜像引用，导入脚本按它推送。
set -euo pipefail

: "${REGISTRY:?REGISTRY is required}"
: "${TAG:?TAG is required}"
OUT="${1:?output directory}"
PLATFORMS="${PLATFORMS:-linux/amd64,linux/arm64}"
BASE_TAG="${BASE_TAG:-1}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
command -v skopeo >/dev/null || { echo "skopeo is required" >&2; exit 1; }

"$ROOT/deploy/check-arch.sh" --own "$REGISTRY" "$TAG" "$PLATFORMS"
"$ROOT/deploy/check-arch.sh" --list "$ROOT/deploy/third-party-images.txt" "$PLATFORMS"

mkdir -p "$OUT/images"
: > "$OUT/images/images.txt"
refs=()
for img in basira-gateway basira-iam basira-biz basira-ntf basira-audit basira-model basira-source basira-data \
           basira-web-workbench basira-web-admin basira-audio-adapter; do
  refs+=("$REGISTRY/$img:$TAG")
done
refs+=("$REGISTRY/postgres:$BASE_TAG")
while read -r ref _; do
  [[ -z "$ref" || "$ref" == \#* ]] && continue
  [[ "$ref" == node:* ]] && continue   # 只用于构建
  refs+=("$ref")
done < "$ROOT/deploy/third-party-images.txt"

IFS=',' read -ra plats <<< "$PLATFORMS"
for ref in "${refs[@]}"; do
  name="$(echo "$ref" | tr '/:@' '___')"
  file="$OUT/images/$name.tar"
  if [[ ${#plats[@]} -gt 1 ]]; then
    # 保留多架构清单。--multi-arch=all 会连同清单中的其他架构（如 ppc64le）一起保存，包略大，不影响使用
    skopeo copy --multi-arch=all --preserve-digests "docker://$ref" "oci-archive:$file:$ref"
  else
    p="${plats[0]}"
    skopeo copy --override-os "${p%%/*}" --override-arch "${p##*/}" "docker://$ref" "oci-archive:$file:$ref"
  fi
  echo "$name.tar $ref" >> "$OUT/images/images.txt"
  echo "saved $ref"
done
(cd "$OUT/images" && sha256sum ./*.tar > SHA256SUMS)
echo "platforms: $PLATFORMS" > "$OUT/images/PLATFORMS"
echo "done: $OUT/images"
