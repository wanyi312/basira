# 业务服务（报告 PDF）和通知交付服务（水印）的基础镜像：Temurin 21 JRE + 字体。
# 字体必须是 TrueType 轮廓（.ttf），PDFBox 不能嵌入 CFF 轮廓的 .otf/.ttc：
#   - 阿拉伯文：Ubuntu 的 fonts-noto-core 自带 NotoNaskhArabic-Regular.ttf、NotoSans-Regular.ttf
#   - 中文：Noto Sans SC（TrueType 版本）由打包人员放到 fonts/ 目录（离线环境不能在构建时下载），见 fonts/README.md
# 服务的环境变量：BIZ_PDF_FONTS、NTF_WATERMARK_FONTS 指向 /opt/basira/fonts 下的文件（Helm values 中已配置）。
ARG BASE=eclipse-temurin:21-jre-noble
FROM ${BASE}
# 可选：Ubuntu 官方源很慢时指定镜像站，如 https://mirrors.huaweicloud.com/ubuntu-ports（arm64）或 …/ubuntu（amd64）
ARG UBUNTU_MIRROR=
RUN if [ -n "$UBUNTU_MIRROR" ]; then sed -i -E "s#http://(ports\.ubuntu\.com/ubuntu-ports|archive\.ubuntu\.com/ubuntu|security\.ubuntu\.com/ubuntu)#$UBUNTU_MIRROR#g" /etc/apt/sources.list.d/ubuntu.sources; fi \
 && apt-get update \
 && apt-get install -y --no-install-recommends fonts-noto-core \
 && rm -rf /var/lib/apt/lists/* \
 && mkdir -p /opt/basira/fonts \
 && cp /usr/share/fonts/truetype/noto/NotoNaskhArabic-Regular.ttf /usr/share/fonts/truetype/noto/NotoSans-Regular.ttf /opt/basira/fonts/ \
 && groupadd -g 10001 basira && useradd -u 10001 -g 10001 -M -s /usr/sbin/nologin basira
COPY fonts/*.ttf /opt/basira/fonts/
# 不依赖构建机的 umask：服务以 10001 运行，字体必须所有人可读（2026-12-16 验证服务器上 umask 027 导致不可读）
RUN chmod 0755 /opt/basira/fonts && chmod 0644 /opt/basira/fonts/*.ttf
USER 10001:10001
