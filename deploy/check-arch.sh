#!/usr/bin/env bash
# 检查镜像是否包含要求的全部平台（默认 linux/amd64 和 linux/arm64）。缺任何一个就失败。
#
#   deploy/check-arch.sh --own REGISTRY TAG [PLATFORMS]     检查本项目构建的镜像
#   deploy/check-arch.sh --list FILE [PLATFORMS]            检查第三方镜像清单（third-party-images.txt）
#
# 使用 skopeo（离线打包机上通常已有）；没有时用 docker buildx imagetools。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OWN=(basira-gateway basira-iam basira-biz basira-ntf basira-audit basira-model basira-source basira-data
     basira-web-workbench basira-web-admin basira-audio-adapter)

platforms_of() {
  local ref="$1"
  if command -v skopeo >/dev/null 2>&1; then
    skopeo inspect --raw "docker://$ref" | python3 -c '
import json, sys
m = json.load(sys.stdin)
for x in m.get("manifests", []):
    p = x.get("platform") or {}
    if p.get("os") and p.get("architecture") not in (None, "unknown"):
        print(p["os"] + "/" + p["architecture"])
if "manifests" not in m:
    print("single-arch")'
  else
    docker buildx imagetools inspect --raw "$ref" | python3 -c '
import json, sys
m = json.load(sys.stdin)
for x in m.get("manifests", []):
    p = x.get("platform") or {}
    if p.get("os") and p.get("architecture") not in (None, "unknown"):
        print(p["os"] + "/" + p["architecture"])
if "manifests" not in m:
    print("single-arch")'
  fi
}

check() {
  local ref="$1" want="$2" have missing=()
  have="$(platforms_of "$ref" | sort -u | tr '\n' ' ')"
  IFS=',' read -ra ws <<< "$want"
  for w in "${ws[@]}"; do
    [[ " $have " == *" $w "* ]] || missing+=("$w")
  done
  if [[ ${#missing[@]} -gt 0 ]]; then
    printf 'FAIL  %-70s has: %s missing: %s\n' "$ref" "${have:-none}" "${missing[*]}"
    return 1
  fi
  printf 'ok    %-70s %s\n' "$ref" "$have"
}

fail=0
case "${1:-}" in
  --own)
    reg="${2:?registry}"; tag="${3:?tag}"; want="${4:-linux/amd64,linux/arm64}"
    for img in "${OWN[@]}"; do check "$reg/$img:$tag" "$want" || fail=1; done
    for base in jre-ffmpeg jre-fonts postgres; do check "$reg/$base:${BASE_TAG:-1}" "$want" || fail=1; done
    ;;
  --list)
    file="${2:?file}"; want="${3:-linux/amd64,linux/arm64}"
    while read -r ref _; do
      [[ -z "$ref" || "$ref" == \#* ]] && continue
      check "$ref" "$want" || fail=1
    done < "$file"
    ;;
  *)
    sed -n '2,8p' "$0"; exit 2 ;;
esac
exit "$fail"
