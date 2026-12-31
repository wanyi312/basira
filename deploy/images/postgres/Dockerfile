# 数据库镜像（CloudNativePG 使用）：PostgreSQL 16 + PostGIS + pgvector + h3，amd64 + arm64。
# 官方 postgis/postgis 镜像只有 amd64，所以以 CloudNativePG 的 PostGIS 镜像（多架构，Debian）为基础，
# 再从 PGDG 软件源安装 pgvector 和 h3（地理栅格图层，两种架构都有）。数据/知识服务的扩展迁移在 db/ext（DATA_FLYWAY_LOCATIONS）。
# 注意：不带后缀的 postgis:16 标签只有 amd64（2026-12-16 在 ARM 服务器上发现），必须用带 standard 的标签
# 备份（评审 Z12）：standard 镜像不带 barman-cloud，CloudNativePG 的 barmanObjectStore（WAL 归档、基础备份、恢复）
# 需要它，所以从 Debian 源安装 barman-cli-cloud（含 S3 所需的 boto3）。
ARG BASE=ghcr.io/cloudnative-pg/postgis:16-3.6-standard-trixie
FROM ${BASE}
# standard 系列镜像没有设置 PG_MAJOR 环境变量（基础镜像设置了时以它为准）
ARG PG_MAJOR=16
USER root
# 可选：国内构建机访问 Debian、PGDG 官方源很慢时，指定镜像站（如 https://mirrors.huaweicloud.com/debian 和
# https://mirrors.huaweicloud.com/postgresql/repos/apt）。不指定时用官方源。
ARG DEBIAN_MIRROR=
ARG PGDG_MIRROR=
RUN if [ -n "$DEBIAN_MIRROR" ]; then sed -i "s|http://deb.debian.org/debian|$DEBIAN_MIRROR|g" /etc/apt/sources.list.d/debian.sources; fi \
 && if [ -n "$PGDG_MIRROR" ]; then sed -i "s|https://apt.postgresql.org/pub/repos/apt|$PGDG_MIRROR|g" /etc/apt/sources.list.d/pgdg.sources; fi \
 && apt-get update \
 && apt-get install -y --no-install-recommends "postgresql-${PG_MAJOR}-pgvector" "postgresql-${PG_MAJOR}-h3" \
      barman-cli-cloud python3-boto3 \
 && rm -rf /var/lib/apt/lists/* \
 && test -f "/usr/share/postgresql/${PG_MAJOR}/extension/vector.control" \
 && test -f "/usr/share/postgresql/${PG_MAJOR}/extension/postgis.control" \
 && test -f "/usr/share/postgresql/${PG_MAJOR}/extension/h3.control" \
 && command -v barman-cloud-wal-archive && command -v barman-cloud-backup && command -v barman-cloud-restore
USER 26
