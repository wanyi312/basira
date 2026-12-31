"""工作节点基类：Kafka 领取、服务令牌、心跳、结果回传。"""

from __future__ import annotations

import json
import logging
import os
import signal
import socket
import threading
import time
from dataclasses import dataclass
from typing import Any, Callable

import requests
from confluent_kafka import Consumer, KafkaError

log = logging.getLogger("basira.worker")


class StepError(Exception):
    """步骤失败。``retryable=False`` 时模型引擎不再重试（例如输入本身无法处理）。"""

    def __init__(self, code: str, message: str, retryable: bool = True):
        super().__init__(message)
        self.code = code
        self.retryable = retryable


@dataclass
class WorkItem:
    job_id: str
    step_id: str
    run_token: str
    attempt: int
    capability: str
    provider_id: str
    model_name: str
    org_id: str
    asset_id: str | None
    mime_type: str | None
    language: str | None
    duration_ms: int | None
    classification: str | None
    params: dict[str, Any]
    inputs: dict[str, dict[str, Any]]
    heartbeat_interval_s: int
    cancelled: threading.Event

    @staticmethod
    def parse(data: dict[str, Any]) -> "WorkItem":
        return WorkItem(
            job_id=data["job_id"], step_id=data["step_id"], run_token=data["run_token"],
            attempt=int(data.get("attempt", 1)), capability=data["capability"], provider_id=data["provider_id"],
            model_name=data.get("model_name", ""), org_id=data["org_id"], asset_id=data.get("asset_id"),
            mime_type=data.get("mime_type"), language=data.get("language"), duration_ms=data.get("duration_ms"),
            classification=data.get("classification"), params=data.get("params") or {}, inputs=data.get("inputs") or {},
            heartbeat_interval_s=int(data.get("heartbeat_interval_s", 20)), cancelled=threading.Event())

    def segments(self) -> list[dict[str, Any]]:
        """前序步骤产出的文本段（转写、文本抽取、文本载入，按此顺序取第一个有的）。"""
        for cap in ("asr", "text.extract", "text.load"):
            segs = (self.inputs.get(cap) or {}).get("segments")
            if isinstance(segs, list):
                return segs
        return []


class Worker:
    """子类实现 :meth:`handle`，返回与模型引擎内置实现相同结构的输出（见 README）。"""

    capabilities: tuple[str, ...] = ()

    def __init__(self) -> None:
        env = os.environ
        self.model_uri = env.get("MODEL_URI", "http://basira-model:8085").rstrip("/")
        self.iam_uri = env.get("IAM_URI", "http://basira-iam:8081").rstrip("/")
        self.data_uri = env.get("DATA_URI", "http://basira-data:8087").rstrip("/")
        self.client_id = env.get("WORKER_CLIENT_ID", "basira-worker")
        secret_file = env.get("WORKER_CLIENT_SECRET_FILE")
        self.client_secret = open(secret_file).read().strip() if secret_file else env["WORKER_CLIENT_SECRET"]
        self.worker_id = env.get("WORKER_ID", socket.gethostname())
        conf = {
            "bootstrap.servers": env.get("KAFKA_BOOTSTRAP", "basira-kafka-kafka-bootstrap.basira-infra:9092"),
            "group.id": env.get("WORKER_GROUP", "basira-worker-" + "-".join(self.capabilities)),
            "enable.auto.commit": False,
            "auto.offset.reset": "earliest",
            "max.poll.interval.ms": int(env.get("WORKER_MAX_POLL_MS", "3600000")),
        }
        if env.get("KAFKA_SASL_USERNAME"):
            conf.update({
                "security.protocol": env.get("KAFKA_SECURITY_PROTOCOL", "SASL_PLAINTEXT"),
                "sasl.mechanisms": "SCRAM-SHA-512",
                "sasl.username": env["KAFKA_SASL_USERNAME"],
                "sasl.password": env.get("KAFKA_SASL_PASSWORD") or open(env["KAFKA_SASL_PASSWORD_FILE"]).read().strip(),
            })
        self.consumer = Consumer(conf)
        self.http = requests.Session()
        self._token: str | None = None
        self._token_until = 0.0
        self._lock = threading.Lock()
        self._stop = threading.Event()

    # ------------------------------------------------------------------ 子类实现

    def handle(self, item: WorkItem) -> dict[str, Any]:  # pragma: no cover - 子类实现
        raise NotImplementedError

    def units(self, item: WorkItem, output: dict[str, Any]) -> int:
        """计入用量与配额的数量（令牌数、音频秒数）。"""
        return 0

    # ------------------------------------------------------------------ 主循环

    def run(self) -> None:
        topics = ["me.work." + c for c in self.capabilities]
        self.consumer.subscribe(topics)
        signal.signal(signal.SIGTERM, lambda *_: self._stop.set())
        log.info("worker %s subscribed to %s", self.worker_id, topics)
        try:
            while not self._stop.is_set():
                msg = self.consumer.poll(1.0)
                if msg is None:
                    continue
                if msg.error():
                    if msg.error().code() != KafkaError._PARTITION_EOF:
                        log.warning("kafka error: %s", msg.error())
                    continue
                try:
                    envelope = json.loads(msg.value())
                    if envelope.get("type") == "me.work.requested":
                        self._process(WorkItem.parse(envelope["data"]))
                except Exception:  # noqa: BLE001 - 单条失败不影响后续；租约过期后模型引擎会重新投递
                    log.exception("cannot process message at offset %s", msg.offset())
                self.consumer.commit(msg, asynchronous=False)
        finally:
            self.consumer.close()

    def _process(self, item: WorkItem) -> None:
        if not self._heartbeat(item):
            log.info("step %s/%s already taken over, skipped", item.job_id, item.step_id)
            return
        beat = threading.Thread(target=self._beat_loop, args=(item,), daemon=True)
        beat.start()
        started = time.monotonic()
        body: dict[str, Any] = {"run_token": item.run_token, "worker_id": self.worker_id}
        try:
            output = self.handle(item)
            body.update(output=output, units=self.units(item, output))
        except StepError as e:
            body["error"] = {"code": e.code, "message": str(e)[:500], "retryable": e.retryable}
        except Exception as e:  # noqa: BLE001
            log.exception("step %s/%s failed", item.job_id, item.step_id)
            body["error"] = {"code": "WORKER_ERROR", "message": f"{type(e).__name__}: {e}"[:500], "retryable": True}
        finally:
            item.cancelled.set()
        body["duration_ms"] = int((time.monotonic() - started) * 1000)
        r = self._post(item, "result", body)
        log.info("step %s/%s result %s", item.job_id, item.step_id, "accepted" if r.get("accepted") else "discarded")

    def _beat_loop(self, item: WorkItem) -> None:
        while not item.cancelled.wait(item.heartbeat_interval_s):
            try:
                if not self._heartbeat(item):
                    log.info("step %s/%s lease lost, abandoning", item.job_id, item.step_id)
                    item.cancelled.set()
            except requests.RequestException as e:
                log.warning("heartbeat failed: %s", e)

    def _heartbeat(self, item: WorkItem) -> bool:
        return bool(self._post(item, "heartbeat", {"run_token": item.run_token, "worker_id": self.worker_id}).get("continue"))

    # ------------------------------------------------------------------ HTTP

    def _post(self, item: WorkItem, action: str, body: dict[str, Any]) -> dict[str, Any]:
        url = f"{self.model_uri}/internal/worker/jobs/{item.job_id}/steps/{item.step_id}/{action}"
        r = self.http.post(url, json=body, headers=self.headers(item.org_id), timeout=30)
        if r.status_code == 401:
            self._token = None
            r = self.http.post(url, json=body, headers=self.headers(item.org_id), timeout=30)
        r.raise_for_status()
        return r.json().get("data") or {}

    def headers(self, org_id: str) -> dict[str, str]:
        return {"Authorization": "Bearer " + self.token(), "X-Basira-Org-Id": org_id}

    def token(self) -> str:
        with self._lock:
            if self._token is None or time.time() > self._token_until - 60:
                r = self.http.post(self.iam_uri + "/internal/service-token",
                                   json={"client_id": self.client_id, "client_secret": self.client_secret}, timeout=10)
                r.raise_for_status()
                self._token = r.json()["data"]["token"]
                self._token_until = time.time() + 600
            return self._token

    def download_asset(self, item: WorkItem) -> bytes:
        """下载素材原件（数据服务签发内网下载地址；工作节点服务身份需要 data.content:read）。"""
        r = self.http.get(f"{self.data_uri}/assets/{item.asset_id}/download-url", params={"url_scope": "internal"},
                          headers=self.headers(item.org_id), timeout=10)
        r.raise_for_status()
        url = r.json()["data"]["url"]
        f = self.http.get(url, timeout=300)
        f.raise_for_status()
        return f.content


def main(factory: Callable[[], Worker]) -> None:
    logging.basicConfig(level=os.environ.get("LOG_LEVEL", "INFO"),
                        format='{"ts":"%(asctime)s","level":"%(levelname)s","logger":"%(name)s","message":"%(message)s"}')
    factory().run()
