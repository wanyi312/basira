# 工作节点基础镜像（多架构：docker buildx build --platform linux/amd64,linux/arm64）。
# 具体能力的工作节点以此为基础，加入模型依赖和自己的入口脚本。
FROM python:3.12-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY basira_worker ./basira_worker
COPY example_translate.py .
RUN useradd -r -u 10001 worker
USER 10001
CMD ["python", "example_translate.py"]
