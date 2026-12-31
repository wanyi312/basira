"""示例：翻译工作节点，调用 OpenAI 兼容的推理服务（例如部署在模型服务器上的 vLLM）。

环境变量：LLM_ENDPOINT（如 http://10.0.0.5:8000/v1）、LLM_MODEL；其余见 README。
输出与模型引擎内置的翻译能力相同：``{"target": 语种, "segments": [{"seq": 段序号, "text": 译文}]}``。
"""

import os

import requests

from basira_worker import StepError, Worker, WorkItem
from basira_worker.worker import main


class TranslateWorker(Worker):
    capabilities = ("translate",)

    def handle(self, item: WorkItem) -> dict:
        target = item.params.get("target", "zh")
        out = []
        for seg in item.segments():
            if item.cancelled.is_set():
                raise StepError("LEASE_LOST", "lease lost", retryable=True)
            r = requests.post(os.environ["LLM_ENDPOINT"].rstrip("/") + "/chat/completions", timeout=120, json={
                "model": os.environ.get("LLM_MODEL", item.model_name),
                "messages": [
                    {"role": "system", "content": f"Translate the user text into {target}. Output only the translation."},
                    {"role": "user", "content": seg["text"]},
                ],
                "temperature": 0,
            })
            if r.status_code >= 500:
                raise StepError("PROVIDER_UNAVAILABLE", f"inference returned {r.status_code}")
            r.raise_for_status()
            out.append({"seq": seg["seq"], "text": r.json()["choices"][0]["message"]["content"].strip()})
        return {"target": target, "segments": out}


if __name__ == "__main__":
    main(TranslateWorker)
