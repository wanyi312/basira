# Basira 音频适配服务（模型引擎服务详细设计 16.13）：转写（远端降噪 + 远端转写引擎）、说话人分离、声纹提取（sherpa-onnx）。
# 多架构：docker buildx build --platform linux/amd64,linux/arm64 …；ffmpeg、sherpa-onnx、numpy 两种架构都有现成包。
# 说话人模型在构建时下载并校验 sha256，打进镜像，离线环境不需要再联网。
ARG PY_IMAGE=python:3.11-slim-bookworm
FROM ${PY_IMAGE}

# 可选镜像站：Debian 源（如 https://mirrors.aliyun.com/debian）、PyPI（如 https://mirrors.aliyun.com/pypi/simple/）、
# Hugging Face（如 https://hf-mirror.com）
ARG DEBIAN_MIRROR=
ARG PIP_INDEX_URL=https://pypi.org/simple
ARG HF_ENDPOINT=https://huggingface.co
# pyannote segmentation-3.0（MIT）的 ONNX 版与 3D-Speaker CAM++ 中英文增强版（Apache-2.0），由 sherpa-onnx 项目转换发布
ARG SEGMENTATION_MODEL_PATH=csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/main/model.onnx
ARG SEGMENTATION_MODEL_SHA256=220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079
ARG EMBEDDING_MODEL_PATH=csukuangfj/speaker-embedding-models/resolve/main/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx
ARG EMBEDDING_MODEL_SHA256=53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b

ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 \
    SEGMENTATION_MODEL=/models/segmentation.onnx EMBEDDING_MODEL=/models/embedding.onnx

RUN if [ -n "$DEBIAN_MIRROR" ]; then sed -i -E "s#https?://deb\.debian\.org/debian#$DEBIAN_MIRROR#g" /etc/apt/sources.list.d/debian.sources; fi \
 && apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg curl ca-certificates \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd -g 10001 basira && useradd -u 10001 -g 10001 -M -s /usr/sbin/nologin basira

COPY requirements.txt /app/requirements.txt
RUN pip install --no-cache-dir --root-user-action=ignore -i "$PIP_INDEX_URL" -r /app/requirements.txt

RUN mkdir -p /models \
 && curl -fL --retry 5 --retry-delay 5 -o /models/segmentation.onnx "$HF_ENDPOINT/$SEGMENTATION_MODEL_PATH" \
 && curl -fL --retry 5 --retry-delay 5 -o /models/embedding.onnx "$HF_ENDPOINT/$EMBEDDING_MODEL_PATH" \
 && echo "$SEGMENTATION_MODEL_SHA256  /models/segmentation.onnx" | sha256sum -c - \
 && echo "$EMBEDDING_MODEL_SHA256  /models/embedding.onnx" | sha256sum -c - \
 && chmod 444 /models/*.onnx

COPY app /app/app
COPY tests /app/tests
# 构建时跑一遍测试（含 ffmpeg 重采样与真实说话人模型）
RUN cd /app && python -I tests/test_adapter.py && rm -rf /app/tests

USER 10001:10001
WORKDIR /app
EXPOSE 8080
ENTRYPOINT ["python", "-I", "/app/app/audio_adapter.py"]
