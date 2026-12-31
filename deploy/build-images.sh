#!/usr/bin/env bash
# 构建并推送 Basira 全部镜像，每个镜像都是 linux/amd64 + linux/arm64 的多架构清单（部署与运维设计 4.5）。
#
#   REGISTRY=harbor.example/basira TAG=1.0.0-a1b2c3d deploy/build-images.sh
#
# 环境变量：
#   REGISTRY   镜像仓库前缀（必填）
#   TAG        版本标签（必填，版本号加提交号，不使用 latest）
#   BASE_TAG   自建基础镜像的标签（默认 1）
#   PLATFORMS  默认 linux/amd64,linux/arm64；只交付一种架构时可以只写一个
#   SKIP_TESTS 设为 1 时 Maven 跳过测试（流水线中测试已在前面的阶段跑过）
#
# 前提：docker buildx（builder 支持目标平台：跨架构构建需要 QEMU binfmt 或对应架构的远程 builder）、JDK 21、已登录镜像仓库。
# Java 镜像由 Jib 构建，不需要 Docker 守护进程，也不需要 QEMU（Jib 只是把 jar 分层叠在各架构的基础镜像上）。
set -euo pipefail

: "${REGISTRY:?REGISTRY is required}"
: "${TAG:?TAG is required}"
BASE_TAG="${BASE_TAG:-1}"
PLATFORMS="${PLATFORMS:-linux/amd64,linux/arm64}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MVN="${MVN:-mvn}"

log() { printf '\n==> %s\n' "$*"; }

if [[ ! -f "$ROOT/deploy/images/jre-fonts/fonts/NotoSansSC-Regular.ttf" ]]; then
  echo "missing deploy/images/jre-fonts/fonts/NotoSansSC-Regular.ttf (see fonts/README.md)" >&2
  exit 1
fi

log "Base images ($PLATFORMS)"
for base in jre-ffmpeg jre-fonts postgres; do
  docker buildx build --platform "$PLATFORMS" --pull --push \
    -t "$REGISTRY/$base:$BASE_TAG" "$ROOT/deploy/images/$base"
done

log "Java services (Jib, $PLATFORMS)"
jib_platforms=()
IFS=',' read -ra plats <<< "$PLATFORMS"
for p in "${plats[@]}"; do jib_platforms+=("${p#linux/}"); done
if [[ ${#jib_platforms[@]} -eq 1 ]]; then
  # 只交付一种架构：覆盖 pom 中的两个平台
  jib_from=(-Djib.from.platforms="linux/${jib_platforms[0]}")
else
  jib_from=()
fi
skip=()
[[ "${SKIP_TESTS:-0}" == "1" ]] && skip=(-DskipTests)
(cd "$ROOT/platform" && "$MVN" -B -Pimage package "${skip[@]}" "${jib_from[@]}" \
  -Dimage.registry="$REGISTRY" -Dimage.tag="$TAG" -Dimage.base.tag="$BASE_TAG")

log "Frontends ($PLATFORMS)"
for app in workbench admin; do
  docker buildx build --platform "$PLATFORMS" --pull --push \
    --build-arg APP="$app" --build-context web="$ROOT/deploy/images/web" \
    -f "$ROOT/deploy/images/web/Dockerfile" -t "$REGISTRY/basira-web-$app:$TAG" "$ROOT/frontend"
done

log "Audio adapter ($PLATFORMS)"
# 可选镜像站：AUDIO_BUILD_ARGS="--build-arg PIP_INDEX_URL=… --build-arg HF_ENDPOINT=… --build-arg DEBIAN_MIRROR=…"
# shellcheck disable=SC2086
docker buildx build --platform "$PLATFORMS" --pull --push ${AUDIO_BUILD_ARGS:-} \
  -t "$REGISTRY/basira-audio-adapter:$TAG" "$ROOT/platform/basira-audio-adapter"

log "Checking platforms"
"$ROOT/deploy/check-arch.sh" --own "$REGISTRY" "$TAG" "$PLATFORMS"
