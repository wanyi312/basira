# Basira 外部工作节点（Python）

模型引擎中种类为 `WORKER` 的提供方不由模型引擎直接调用，而是把作业步骤投递给外部工作节点，适合部署在模型服务器上、
需要 GPU 或 Python 生态的模型（语音转写、说话人分离、声纹、OCR 等）。

## 协议

1. 模型引擎领取步骤后，把消息写入 `me.work.<能力>`（如 `me.work.asr`）。消息是标准事件信封，`type` 为
   `me.work.requested`，`data` 包含：`job_id`、`step_id`、`run_token`、`attempt`、`capability`、`provider_id`、
   `model_name`、`org_id`、`asset_id`、`mime_type`、`language`、`duration_ms`、`classification`、`params`、
   `inputs`（前序步骤的输出）、`lease_until`、`heartbeat_interval_s`。
2. 工作节点按 `heartbeat_interval_s` 调用 `POST /internal/worker/jobs/{job_id}/steps/{step_id}/heartbeat`
   `{run_token, worker_id}`，把租约延长 90 秒。返回 `continue: false` 时立即放弃。
3. 完成后调用 `POST /internal/worker/jobs/{job_id}/steps/{step_id}/result`：
   成功 `{run_token, worker_id, output, units, duration_ms}`；失败 `{run_token, error: {code, message, retryable}}`。
   返回 `accepted: false` 表示结果已过期（被丢弃）。
4. 工作节点失联时租约过期，模型引擎把步骤重新排队，以新的执行令牌再次投递（可能投递给另一个工作节点）。

调用都带服务令牌（客户端 `basira-worker`，权限 `me.worker:execute`、`data.content:read`）和消息头
`X-Basira-Org-Id: <org_id>`。

## 输出结构

与模型引擎内置实现一致，后续步骤（入库等）不区分来源：

| 能力 | 输出 |
|---|---|
| asr | `{language, segments: [{seq, start_ms, end_ms, text}], duration_seconds}` |
| translate | `{target, segments: [{seq, text}]}` |
| diarize | `{turns: [{speaker, start_ms, end_ms}]}` |
| embed | `{vectors: [[...]], model}` |

## 部署

```
docker buildx build --platform linux/amd64,linux/arm64 -t <registry>/basira/worker-translate:<tag> --push .
```

环境变量：`MODEL_URI`、`IAM_URI`、`DATA_URI`、`WORKER_CLIENT_SECRET(_FILE)`、`KAFKA_BOOTSTRAP`，
启用 Kafka SASL 时 `KAFKA_SASL_USERNAME=basira-worker`、`KAFKA_SASL_PASSWORD(_FILE)`。
在管理台“模型提供方”中新增种类为 WORKER 的提供方（无需地址），作业即会投递给工作节点。
