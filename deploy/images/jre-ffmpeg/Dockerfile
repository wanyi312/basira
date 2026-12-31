# 信源服务的基础镜像：Temurin 21 JRE + ffprobe（媒体探测，信源设计 3.4）。
# 多架构构建：docker buildx build --platform linux/amd64,linux/arm64 …（见 deploy/build-images.sh）
# Ubuntu 的 ffmpeg 包两种架构都有，同一个 Dockerfile 即可。
ARG BASE=eclipse-temurin:21-jre-noble
FROM ${BASE}
# 可选：Ubuntu 官方源很慢时指定镜像站，如 https://mirrors.huaweicloud.com/ubuntu-ports（arm64）或 …/ubuntu（amd64）
ARG UBUNTU_MIRROR=
RUN if [ -n "$UBUNTU_MIRROR" ]; then sed -i -E "s#http://(ports\.ubuntu\.com/ubuntu-ports|archive\.ubuntu\.com/ubuntu|security\.ubuntu\.com/ubuntu)#$UBUNTU_MIRROR#g" /etc/apt/sources.list.d/ubuntu.sources; fi \
 && apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg \
 && rm -rf /var/lib/apt/lists/* \
 && ffprobe -version | head -1 \
 && groupadd -g 10001 basira && useradd -u 10001 -g 10001 -M -s /usr/sbin/nologin basira
USER 10001:10001
