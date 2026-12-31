#!/usr/bin/env bash
# 现场导入镜像到甲方的镜像仓库（Harbor），保留多架构清单，Kubernetes 节点按自己的架构拉取对应的镜像。
#
#   TARGET=harbor.customer.local/basira deploy/import-offline.sh /path/to/package/images
#
# 第三方镜像推送到 $TARGET/third-party/<原名>，Helm values 中的 global.imageRegistry 指向 $TARGET。
set -euo pipefail

: "${TARGET:?TARGET is required}"
DIR="${1:?images directory}"
command -v skopeo >/dev/null || { echo "skopeo is required" >&2; exit 1; }
(cd "$DIR" && sha256sum -c SHA256SUMS)
echo "package platforms: $(cat "$DIR/PLATFORMS" 2>/dev/null || echo unknown)"

while read -r file ref; do
  path="${ref%%@*}"
  repo_tag="${path##*/}"           # 最后一段 name:tag
  case "$ref" in
    */basira-*|*/postgres:*|*/jre-*) dest="$TARGET/$repo_tag" ;;
    *) dest="$TARGET/third-party/$(echo "${path%:*}" | tr '/' '-'):${path##*:}" ;;
  esac
  skopeo copy --multi-arch=all --preserve-digests "oci-archive:$DIR/$file" "docker://$dest"
  echo "imported $dest"
done < "$DIR/images.txt"
