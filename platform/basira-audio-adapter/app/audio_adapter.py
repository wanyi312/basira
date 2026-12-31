"""Basira 音频适配服务（模型引擎服务详细设计 16.13）。

把三类音频能力统一成模型引擎已经使用的 OpenAI 兼容协议，模型引擎不需要为每家引擎写代码：

* ``POST /v1/audio/transcriptions`` + ``response_format=verbose_json``（语音转写）：
  音频先转成 16 kHz / 单声道 / 16 bit 裸 PCM，交给远端降噪服务；降噪完成后，把降噪结果的下载地址
  作为音频地址提交给远端转写引擎（引擎所在主机访问不到集群，只能从降噪服务取音频），返回带时间的分段。
* ``POST /v1/audio/transcriptions`` + ``response_format=diarized_json``（说话人分离）：
  本地 sherpa-onnx（pyannote segmentation-3.0 + 3D-Speaker CAM++），返回 ``segments[].speaker/start/end``。
* ``POST /v1/audio/voiceprints``（声纹提取，Basira 声纹适配协议）：按说话人拼接其时段的音频，
  用与说话人分离相同的 CAM++ 模型提取 192 维向量（已归一化）。
* ``POST /v1/images/ocr``（图片文字识别，Basira OCR 适配协议）：表单字段 ``file``（JPEG / PNG / BMP，3 MB 以内），
  交给远端图文识别引擎（图灵 uocr v2），返回按阅读顺序排列的版面块 ``{"model", "pages": [{"width", "height",
  "blocks": [{"lines": [...], "confidence"}]}]}``。

降噪不改变音频长度，转写和说话人分离用的是同一条时间轴，模型引擎按时间重叠把分段归到说话人。
只依赖标准库 + numpy + sherpa-onnx，音频解码用 ffmpeg。
"""
from __future__ import annotations

import json
import logging
import os
import re
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

log = logging.getLogger("audio-adapter")

SAMPLE_RATE = 16000
BYTES_PER_SECOND = SAMPLE_RATE * 2


def _env_int(name: str, default: int) -> int:
    v = os.environ.get(name, "").strip()
    return int(v) if v else default


def _env_float(name: str, default: float) -> float:
    v = os.environ.get(name, "").strip()
    return float(v) if v else default


def _env_bool(name: str, default: bool) -> bool:
    v = os.environ.get(name, "").strip().lower()
    return default if not v else v in ("1", "true", "yes", "on")


class Config:
    def __init__(self) -> None:
        self.port = _env_int("PORT", 8080)
        self.denoise_url = os.environ.get("DENOISE_URL", "").rstrip("/")
        # 转写引擎取降噪结果时用的地址（引擎和降噪服务在同一台主机时可以写 127.0.0.1）
        self.denoise_url_for_engine = (os.environ.get("DENOISE_URL_FOR_ENGINE", "").rstrip("/") or self.denoise_url)
        self.asr_url = os.environ.get("ASR_URL", "").rstrip("/")
        self.asr_path = os.environ.get("ASR_PATH", "/tuling/asrc/v3/process")
        self.asr_language_property = os.environ.get("ASR_LANGUAGE_PROPERTY", "srec_param_isUseAdaptor_LanguageType")
        # 语种代码 → 引擎语种名
        self.languages = dict(
            kv.split(":", 1) for kv in os.environ.get("ASR_LANGUAGES", "zh:chinese,en:english,ar:arabic,ru:russian,fa:persian,ur:urdu").split(",") if ":" in kv)
        # 默认为空：没有语种时报 language_required。引擎对不认识的语种名不报错，静默按英语转写出看似通顺的乱码
        # （2026-12-26 实测），所以不能猜语种
        self.default_language = os.environ.get("DEFAULT_LANGUAGE", "").strip().lower()
        self.max_upload = _env_int("MAX_UPLOAD_MB", 210) * 1024 * 1024
        self.asr_concurrency = _env_int("ASR_CONCURRENCY", 2)
        self.denoise_timeout = _env_int("DENOISE_TIMEOUT_SECONDS", 3600)
        self.asr_timeout = _env_int("ASR_TIMEOUT_SECONDS", 3600)
        self.ffmpeg_timeout = _env_int("FFMPEG_TIMEOUT_SECONDS", 600)
        self.speaker_concurrency = _env_int("SPEAKER_CONCURRENCY", 2)
        self.speaker_threads = _env_int("SPEAKER_THREADS", 4)
        self.cluster_threshold = _env_float("CLUSTER_THRESHOLD", 0.5)
        self.diarize_denoise = _env_bool("DIARIZE_DENOISE", False)
        self.voiceprint_max_seconds = _env_int("VOICEPRINT_MAX_SECONDS", 120)
        self.segmentation_model = os.environ.get("SEGMENTATION_MODEL", "/models/segmentation.onnx")
        self.embedding_model = os.environ.get("EMBEDDING_MODEL", "/models/embedding.onnx")
        self.speaker_model_name = os.environ.get("SPEAKER_MODEL_NAME", "3dspeaker-campplus-zh-en-16k-advanced")
        self.tmp = os.environ.get("TMPDIR", tempfile.gettempdir())
        # 图文识别引擎（未配置时 /v1/images/ocr 返回 503）
        self.ocr_url = os.environ.get("OCR_URL", "").rstrip("/")
        self.ocr_path = os.environ.get("OCR_PATH", "/tuling/uocr/v2/recognize")
        self.ocr_category = os.environ.get("OCR_CATEGORY", "atlas.mix")
        self.ocr_timeout = _env_int("OCR_TIMEOUT_SECONDS", 120)
        self.ocr_concurrency = _env_int("OCR_CONCURRENCY", 4)
        self.ocr_max_bytes = _env_int("OCR_MAX_BYTES", 3 * 1024 * 1024)


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str) -> None:
        super().__init__(message)
        self.status, self.code, self.message = status, code, message


# ---------------------------------------------------------------- 请求解析与音频


def parse_form(content_type: str, body: bytes) -> tuple[dict[str, str], dict[str, bytes]]:
    """解析 multipart/form-data，返回 (普通字段, 文件字段)。"""
    m = re.search(r'boundary="?([^";]+)"?', content_type or "")
    if not (content_type or "").lower().startswith("multipart/form-data") or not m:
        raise ApiError(400, "invalid_request", "multipart/form-data required")
    delim = b"--" + m.group(1).encode("latin-1")
    fields: dict[str, str] = {}
    files: dict[str, bytes] = {}
    pos = body.find(delim)
    if pos < 0:
        raise ApiError(400, "invalid_request", "malformed multipart body")
    while True:
        pos += len(delim)
        if body[pos:pos + 2] == b"--":
            return fields, files
        if body[pos:pos + 2] != b"\r\n":
            raise ApiError(400, "invalid_request", "malformed multipart body")
        pos += 2
        head_end = body.find(b"\r\n\r\n", pos)
        if head_end < 0:
            raise ApiError(400, "invalid_request", "malformed multipart body")
        headers = body[pos:head_end].decode("utf-8", "replace")
        nxt = body.find(b"\r\n" + delim, head_end + 4)
        if nxt < 0:
            raise ApiError(400, "invalid_request", "malformed multipart body")
        data = body[head_end + 4:nxt]
        disposition = next((h for h in headers.split("\r\n") if h.lower().startswith("content-disposition:")), "")
        name = re.search(r'\bname="([^"]*)"', disposition)
        if name:
            if re.search(r'\bfilename="', disposition):
                files[name.group(1)] = data
            else:
                fields[name.group(1)] = data.decode("utf-8", "replace")
        pos = nxt + 2


def to_pcm(cfg: Config, data: bytes) -> bytes:
    """任意格式音频 → 16 kHz / 单声道 / s16le 裸 PCM（降噪服务和转写引擎都只接受这种格式）。"""
    if not data:
        raise ApiError(400, "invalid_audio", "empty audio file")
    with tempfile.NamedTemporaryFile(dir=cfg.tmp, suffix=".audio") as f:
        f.write(data)
        f.flush()
        try:
            r = subprocess.run(
                ["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-i", f.name, "-vn",
                 "-ac", "1", "-ar", str(SAMPLE_RATE), "-acodec", "pcm_s16le", "-f", "s16le", "pipe:1"],
                capture_output=True, timeout=cfg.ffmpeg_timeout)
        except subprocess.TimeoutExpired:
            raise ApiError(400, "invalid_audio", "audio decoding timed out")
    if r.returncode != 0 or not r.stdout:
        tail = r.stderr.decode("utf-8", "replace").strip().splitlines()[-1:] or ["no audio stream"]
        raise ApiError(400, "invalid_audio", "cannot decode audio: " + tail[0][:200])
    return r.stdout


def engine_language(cfg: Config, language: str | None) -> tuple[str, str]:
    """返回 (语种代码, 引擎语种名)。没有给语种时用默认语种，没有默认语种报 400 language_required；引擎不支持的语种报 400。"""
    code = (language or "").strip().lower().replace("_", "-").split("-")[0] or cfg.default_language
    if not code:
        raise ApiError(400, "language_required",
                       f"language is required; supported: {', '.join(sorted(cfg.languages))}")
    if code not in cfg.languages:
        raise ApiError(400, "unsupported_language",
                       f"language '{code}' is not supported; supported: {', '.join(sorted(cfg.languages))}")
    return code, cfg.languages[code]


# ---------------------------------------------------------------- 远端降噪与转写


def _http(method: str, url: str, data: bytes | None = None, headers: dict | None = None,
          timeout: float = 60) -> tuple[int, dict, bytes]:
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, {k.lower(): v for k, v in resp.headers.items()}, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, {k.lower(): v for k, v in e.headers.items()}, e.read()
    except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as e:
        raise ApiError(502, "upstream_unreachable", f"{method} {url.split('?')[0]}: {type(e).__name__}")


class Remote:
    def __init__(self, cfg: Config) -> None:
        self.cfg = cfg
        self.asr_slots = threading.BoundedSemaphore(max(1, cfg.asr_concurrency))

    def denoise(self, pcm: bytes) -> tuple[str, bytes]:
        """提交降噪并等待完成，返回 (转写引擎可用的下载地址, 降噪后的 PCM)。"""
        cfg = self.cfg
        if not cfg.denoise_url:
            raise ApiError(503, "not_configured", "DENOISE_URL is not configured")
        boundary = uuid.uuid4().hex
        body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"output_format\"\r\n\r\npcm\r\n"
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.pcm\"\r\n"
                "Content-Type: application/octet-stream\r\n\r\n").encode() + pcm + f"\r\n--{boundary}--\r\n".encode()
        headers = {"Content-Type": f"multipart/form-data; boundary={boundary}"}
        status, _, out = 0, {}, b""
        for attempt in range(3):
            status, _, out = _http("POST", cfg.denoise_url + "/api/v1/denoise", body, headers, timeout=120)
            if status == 202 or status < 500:
                break
            time.sleep(2 * (attempt + 1))
        if status != 202:
            raise ApiError(502, "denoise_failed", f"denoise submit returned {status}: {out[:200].decode('utf-8', 'replace')}")
        try:
            task = json.loads(out)["task_id"]
        except (ValueError, KeyError, TypeError):
            raise ApiError(502, "denoise_failed", "denoise submit returned no task_id")
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", str(task)):
            raise ApiError(502, "denoise_failed", "denoise returned an invalid task_id")
        deadline = time.monotonic() + cfg.denoise_timeout
        while True:
            status, h, out = _http("GET", f"{cfg.denoise_url}/api/v1/denoise/{task}/download", timeout=600)
            if status == 200:
                return f"{cfg.denoise_url_for_engine}/api/v1/denoise/{task}/download", out
            if status != 202:
                raise ApiError(502, "denoise_failed", f"denoise task {task} returned {status}: {out[:200].decode('utf-8', 'replace')}")
            if time.monotonic() > deadline:
                raise ApiError(504, "denoise_timeout", f"denoise task {task} did not finish in time")
            try:
                wait = float(h.get("retry-after") or 2)
            except ValueError:
                wait = 2
            time.sleep(min(max(wait, 0.5), 30))

    def transcribe(self, audio_uri: str, engine_lang: str, task_id: str) -> list[dict]:
        """调用转写引擎，返回 [{start_ms, end_ms, text}]。"""
        cfg = self.cfg
        if not cfg.asr_url:
            raise ApiError(503, "not_configured", "ASR_URL is not configured")
        payload = {"id": task_id, "audio": {"aid": task_id, "uri": audio_uri, "bits": 16, "rate": SAMPLE_RATE, "chnl": 1},
                   "property": {cfg.asr_language_property: engine_lang}}
        with self.asr_slots:
            status, _, out = _http("POST", cfg.asr_url + cfg.asr_path, json.dumps(payload).encode(),
                                   {"Content-Type": "application/json"}, timeout=cfg.asr_timeout)
        if status != 200:
            raise ApiError(502, "asr_failed", f"asr returned {status}: {out[:200].decode('utf-8', 'replace')}")
        try:
            r = json.loads(out)
        except ValueError:
            raise ApiError(502, "asr_failed", "asr returned invalid JSON")
        state = r.get("state") or {}
        if state.get("code") == 31003:  # 无效语音：音频里没有可识别的语音
            return []
        if state.get("code") != 0:
            raise ApiError(502, "asr_failed", f"asr state {state.get('code')}: {str(state.get('failed'))[:200]}")
        segments = []
        for lat in r.get("lattices") or []:
            text = str(lat.get("onebest") or "").strip()
            begin, end = lat.get("begin"), lat.get("end")
            if text and isinstance(begin, (int, float)) and isinstance(end, (int, float)) and end >= begin:
                segments.append({"start_ms": int(begin), "end_ms": int(end), "text": text})
        segments.sort(key=lambda s: s["start_ms"])
        return segments


# ---------------------------------------------------------------- 说话人分离与声纹（sherpa-onnx）


# sherpa-onnx 计算时不释放 GIL：放在线程里会卡住整个进程（健康检查无响应、其他请求排队），
# 所以说话人计算放到独立的工作进程里，HTTP 进程只做转发。
_W: dict = {}


def _worker_init(segmentation: str, embedding: str, threads: int, threshold: float) -> None:
    import numpy as np
    import sherpa_onnx as so
    ex = so.SpeakerEmbeddingExtractor(so.SpeakerEmbeddingExtractorConfig(model=embedding, num_threads=threads))
    _W.update(np=np, so=so, ex=ex, segmentation=segmentation, embedding=embedding, threads=threads, threshold=threshold)


def _worker_samples(pcm: bytes):
    np = _W["np"]
    return np.frombuffer(pcm[: len(pcm) // 2 * 2], dtype="<i2").astype(np.float32) / 32768.0


def _worker_dim() -> int:
    return int(_W["ex"].dim)


def _worker_diarize(pcm: bytes, num_speakers: int | None) -> list[tuple[int, float, float]]:
    so = _W["so"]
    config = so.OfflineSpeakerDiarizationConfig(
        segmentation=so.OfflineSpeakerSegmentationModelConfig(
            pyannote=so.OfflineSpeakerSegmentationPyannoteModelConfig(model=_W["segmentation"]), num_threads=_W["threads"]),
        embedding=so.SpeakerEmbeddingExtractorConfig(model=_W["embedding"], num_threads=_W["threads"]),
        clustering=so.FastClusteringConfig(num_clusters=num_speakers or -1, threshold=_W["threshold"]),
        min_duration_on=0.3, min_duration_off=0.5)
    result = so.OfflineSpeakerDiarization(config).process(_worker_samples(pcm)).sort_by_start_time()
    return [(int(t.speaker), float(t.start), float(t.end)) for t in result]


def _worker_embed(pcm: bytes) -> list[float] | None:
    np, ex = _W["np"], _W["ex"]
    stream = ex.create_stream()
    stream.accept_waveform(SAMPLE_RATE, _worker_samples(pcm))
    stream.input_finished()
    v = np.asarray(ex.compute(stream), dtype=np.float64)
    n = float(np.linalg.norm(v))
    if not np.isfinite(n) or n == 0:
        return None
    return [round(float(x), 6) for x in v / n]


class Speakers:
    """本地说话人分离与声纹提取（sherpa-onnx，工作进程池，进程数 = SPEAKER_CONCURRENCY）。"""

    def __init__(self, cfg: Config) -> None:
        self.cfg = cfg
        self._lock = threading.Lock()
        self._pool = None
        self.dim = self._run(_worker_dim)  # 启动时加载一次，模型文件有问题立即失败

    def _new_pool(self):
        import multiprocessing
        from concurrent.futures import ProcessPoolExecutor
        cfg = self.cfg
        return ProcessPoolExecutor(
            max_workers=max(1, cfg.speaker_concurrency), mp_context=multiprocessing.get_context("spawn"),
            initializer=_worker_init,
            initargs=(cfg.segmentation_model, cfg.embedding_model, cfg.speaker_threads, cfg.cluster_threshold))

    def _run(self, fn, *args):
        from concurrent.futures.process import BrokenProcessPool
        with self._lock:
            if self._pool is None:
                self._pool = self._new_pool()
            pool = self._pool
        try:
            return pool.submit(fn, *args).result()
        except BrokenProcessPool:
            # 工作进程异常退出（如内存超限被杀）：丢弃进程池，下次请求重建
            with self._lock:
                if self._pool is pool:
                    self._pool = None
            pool.shutdown(wait=False, cancel_futures=True)
            raise ApiError(502, "speaker_engine_crashed", "speaker engine worker exited unexpectedly")

    def diarize(self, pcm: bytes, num_speakers: int | None) -> list[dict]:
        turns, order = [], {}
        for speaker, start_s, end_s in self._run(_worker_diarize, pcm, num_speakers):
            # 说话人编号按首次出现的顺序重排：S1 是第一个开口的人
            label = order.setdefault(speaker, f"S{len(order) + 1}")
            start, end = int(round(start_s * 1000)), int(round(end_s * 1000))
            if end > start:
                turns.append({"speaker": label, "start_ms": start, "end_ms": end})
        return turns

    def embed(self, pcm: bytes) -> list[float]:
        v = self._run(_worker_embed, pcm)
        if v is None:
            raise ApiError(502, "voiceprint_failed", "empty voiceprint")
        return v


def speaker_audio(pcm: bytes, turns: list[dict], max_seconds: int) -> dict[str, tuple[bytes, int]]:
    """按说话人拼接其时段的 PCM（最多 max_seconds 秒），返回 {speaker: (pcm, 毫秒数)}。"""
    total = len(pcm) // 2
    parts: dict[str, list[bytes]] = {}
    used: dict[str, int] = {}
    limit = max_seconds * SAMPLE_RATE
    for t in turns:
        sp = t["speaker"]
        a = max(0, int(t["start_ms"]) * SAMPLE_RATE // 1000)
        b = min(total, int(t["end_ms"]) * SAMPLE_RATE // 1000)
        room = limit - used.get(sp, 0)
        if b <= a or room <= 0:
            continue
        b = min(b, a + room)
        parts.setdefault(sp, []).append(pcm[a * 2:b * 2])
        used[sp] = used.get(sp, 0) + (b - a)
    return {sp: (b"".join(p), used[sp] * 1000 // SAMPLE_RATE) for sp, p in parts.items()}


def parse_turns(raw: str | None) -> list[dict]:
    try:
        items = json.loads(raw or "")
    except ValueError:
        raise ApiError(400, "invalid_request", "segments must be JSON")
    if not isinstance(items, list) or not items or len(items) > 10000:
        raise ApiError(400, "invalid_request", "segments must be a non-empty list")
    turns = []
    for it in items:
        if not isinstance(it, dict):
            raise ApiError(400, "invalid_request", "invalid segment")
        sp, a, b = it.get("speaker"), it.get("start_ms"), it.get("end_ms")
        if not isinstance(sp, str) or not sp.strip() or len(sp) > 64 \
                or not isinstance(a, (int, float)) or not isinstance(b, (int, float)) or a < 0 or b <= a:
            raise ApiError(400, "invalid_request", "invalid segment")
        turns.append({"speaker": sp.strip(), "start_ms": int(a), "end_ms": int(b)})
    return turns


# ---------------------------------------------------------------- 业务


# ---------------------------------------------------------------- 图文识别


def _top_left(coord) -> tuple[float, float]:
    """四点坐标的左上角（最小 y、最小 x）；坐标缺失时排在最后。"""
    try:
        return min(float(c["y"]) for c in coord), min(float(c["x"]) for c in coord)
    except (TypeError, KeyError, ValueError):
        return float("inf"), float("inf")


def reading_order(page: dict) -> list[dict]:
    """按版面块整理成阅读顺序：块按左上角从上到下、从左到右；块内的行按引擎给出的顺序；不属于任何块的行各自成块。"""
    lines = {}
    for ln in page.get("lines") or []:
        text = str(ln.get("content") or "").strip()
        if text and isinstance(ln.get("id"), int):
            lines[ln["id"]] = (text, ln.get("conf"), ln.get("coord"))
    blocks, used = [], set()
    for b in page.get("blocks") or []:
        ids = [i for i in (b.get("line_ids") or []) if i in lines and i not in used]
        if not ids:
            continue
        used.update(ids)
        blocks.append((_top_left(b.get("coord")), ids))
    for i, (_, _, coord) in lines.items():
        if i not in used:
            blocks.append((_top_left(coord), [i]))
    blocks.sort(key=lambda b: b[0])
    out = []
    for _, ids in blocks:
        confs = [float(lines[i][1]) for i in ids if isinstance(lines[i][1], (int, float))]
        out.append({"lines": [lines[i][0] for i in ids],
                    "confidence": round(sum(confs) / len(confs), 4) if confs else None})
    return out


def image_kind(data: bytes) -> str | None:
    if data[:3] == b"\xff\xd8\xff":
        return "jpg"
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        return "png"
    if data[:2] == b"BM":
        return "bmp"
    return None


class Ocr:
    """远端图文识别引擎（图灵 uocr v2，单文件接口）。"""

    def __init__(self, cfg: Config) -> None:
        self.cfg = cfg
        self.slots = threading.BoundedSemaphore(max(1, cfg.ocr_concurrency))

    def recognize(self, image: bytes) -> dict:
        cfg = self.cfg
        if not cfg.ocr_url:
            raise ApiError(503, "not_configured", "OCR_URL is not configured")
        kind = image_kind(image)
        if kind is None:
            raise ApiError(400, "unsupported_image", "image must be JPEG, PNG or BMP")
        if len(image) > cfg.ocr_max_bytes:
            raise ApiError(413, "too_large", f"image larger than {cfg.ocr_max_bytes} bytes")
        boundary = uuid.uuid4().hex
        track = uuid.uuid4().hex
        body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"trackId\"\r\n\r\n{track}\r\n"
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"category\"\r\n\r\n{cfg.ocr_category}\r\n"
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"picFile\"; filename=\"page.{kind}\"\r\n"
                f"Content-Type: image/{'jpeg' if kind == 'jpg' else kind}\r\n\r\n").encode() + image + f"\r\n--{boundary}--\r\n".encode()
        headers = {"Content-Type": f"multipart/form-data; boundary={boundary}"}
        with self.slots:
            status, _, out = _http("POST", cfg.ocr_url + cfg.ocr_path, body, headers, timeout=cfg.ocr_timeout)
        if status != 200:
            raise ApiError(502, "ocr_failed", f"ocr returned {status}: {out[:200].decode('utf-8', 'replace')}")
        try:
            r = json.loads(out)
            state = r.get("state") or {}
            if state.get("ok") != 1 and state.get("success") is not True:
                raise ApiError(502, "ocr_failed", f"ocr failed: {str(state.get('failed') or state.get('code'))[:200]}")
            result = r.get("body")
            # 空白页：引擎返回成功，body 为空字符串
            result = (json.loads(result) if result.strip() else {}) if isinstance(result, str) else (result or {})
        except (ValueError, AttributeError, TypeError):
            raise ApiError(502, "ocr_failed", "ocr returned an invalid response")
        pages = []
        for pg in result.get("pages") or []:
            pages.append({"width": pg.get("width"), "height": pg.get("height"), "angle": pg.get("angle"),
                          "blocks": reading_order(pg)})
        return {"model": f"uocr-{cfg.ocr_category}", "engine_version": result.get("version"), "pages": pages}


class Adapter:
    def __init__(self, cfg: Config, remote: Remote | None = None, speakers=None, ocr: Ocr | None = None) -> None:
        self.cfg = cfg
        self.remote = remote or Remote(cfg)
        self._ocr = ocr or Ocr(cfg)
        self._speakers = speakers
        self._speakers_lock = threading.Lock()

    def speakers(self):
        if self._speakers is None:
            with self._speakers_lock:
                if self._speakers is None:
                    self._speakers = Speakers(self.cfg)
        return self._speakers

    def transcriptions(self, fields: dict[str, str], files: dict[str, bytes]) -> dict:
        audio = files.get("file")
        if audio is None:
            raise ApiError(400, "invalid_request", "file is required")
        fmt = (fields.get("response_format") or "verbose_json").strip()
        if fmt == "diarized_json":
            return self._diarize(fields, audio)
        if fmt not in ("verbose_json", "json"):
            raise ApiError(400, "invalid_request", f"unsupported response_format '{fmt}'")
        code, lang = engine_language(self.cfg, fields.get("language"))
        pcm = to_pcm(self.cfg, audio)
        t0 = time.monotonic()
        uri, _ = self.remote.denoise(pcm)
        t1 = time.monotonic()
        segments = self.remote.transcribe(uri, lang, uuid.uuid4().hex)
        t2 = time.monotonic()
        duration = len(pcm) / BYTES_PER_SECOND
        log.info("transcribe lang=%s audio=%.1fs denoise=%.1fs asr=%.1fs segments=%d", code, duration, t1 - t0, t2 - t1, len(segments))
        joiner = "" if code in ("zh", "ja") else " "
        out = {"task": "transcribe", "language": code, "duration": round(duration, 3),
               "text": joiner.join(s["text"] for s in segments)}
        if fmt == "verbose_json":
            out["segments"] = [{"id": i, "start": s["start_ms"] / 1000, "end": s["end_ms"] / 1000, "text": s["text"]}
                               for i, s in enumerate(segments)]
        return out

    def _diarize(self, fields: dict[str, str], audio: bytes) -> dict:
        n = fields.get("num_speakers") or fields.get("max_speakers")
        num = None
        if n:
            if not n.strip().isdigit() or not 1 <= int(n) <= 32:
                raise ApiError(400, "invalid_request", "num_speakers must be 1..32")
            num = int(n)
        pcm = to_pcm(self.cfg, audio)
        if self.cfg.diarize_denoise:
            _, pcm = self.remote.denoise(pcm)
        t0 = time.monotonic()
        turns = self.speakers().diarize(pcm, num)
        duration = len(pcm) / BYTES_PER_SECOND
        log.info("diarize audio=%.1fs took=%.1fs speakers=%d turns=%d", duration, time.monotonic() - t0,
                 len({t["speaker"] for t in turns}), len(turns))
        return {"task": "diarize", "duration": round(duration, 3),
                "segments": [{"id": i, "speaker": t["speaker"], "start": t["start_ms"] / 1000, "end": t["end_ms"] / 1000,
                              "text": ""} for i, t in enumerate(turns)]}

    def voiceprints(self, fields: dict[str, str], files: dict[str, bytes]) -> dict:
        audio = files.get("file")
        if audio is None:
            raise ApiError(400, "invalid_request", "file is required")
        turns = parse_turns(fields.get("segments"))
        pcm = to_pcm(self.cfg, audio)
        t0 = time.monotonic()
        speakers = []
        for sp, (chunk, ms) in speaker_audio(pcm, turns, self.cfg.voiceprint_max_seconds).items():
            if ms < 300:  # 太短的语音提取不出稳定的声纹
                continue
            speakers.append({"speaker": sp, "embedding": self.speakers().embed(chunk), "duration_ms": ms})
        log.info("voiceprints speakers=%d took=%.1fs", len(speakers), time.monotonic() - t0)
        return {"model": self.cfg.speaker_model_name, "speakers": speakers}

    def ocr(self, fields: dict[str, str], files: dict[str, bytes]) -> dict:
        image = files.get("file")
        if image is None:
            raise ApiError(400, "invalid_request", "file is required")
        t0 = time.monotonic()
        out = self._ocr.recognize(image)
        log.info("ocr bytes=%d pages=%d blocks=%d took=%.1fs", len(image), len(out["pages"]),
                 sum(len(p["blocks"]) for p in out["pages"]), time.monotonic() - t0)
        return out

    def health(self, deep: bool) -> dict:
        out = {"status": "ok"}
        if deep:
            for name, url in (("denoise", self.cfg.denoise_url + "/health"),
                              ("asr", self.cfg.asr_url + self.cfg.asr_path.rsplit("/", 1)[0] + "/pool")):
                try:
                    st, _, _ = _http("GET", url, timeout=5)
                    out[name] = "ok" if st == 200 else f"http {st}"
                except ApiError as e:
                    out[name] = e.code
            if self.cfg.ocr_url:
                try:
                    st, _, _ = _http("GET", self.cfg.ocr_url + "/", timeout=5)
                    out["ocr"] = "ok" if st < 500 else f"http {st}"
                except ApiError as e:
                    out["ocr"] = e.code
            out["speaker_model_dim"] = self.speakers().dim
        return out


# ---------------------------------------------------------------- HTTP


def make_handler(adapter: Adapter):
    cfg = adapter.cfg

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        server_version = "basira-audio-adapter"

        def log_message(self, fmt, *args):  # 访问日志由业务日志代替，不记录请求内容
            pass

        def _send(self, status: int, body: dict) -> None:
            data = json.dumps(body, ensure_ascii=False).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _error(self, e: ApiError) -> None:
            self._send(e.status, {"error": {"message": e.message, "type": "invalid_request_error" if e.status < 500 else "server_error",
                                            "code": e.code}})

        def do_GET(self):
            path = self.path.split("?")[0]
            if path in ("/health", "/healthz"):
                try:
                    self._send(200, adapter.health("deep=1" in self.path))
                except ApiError as e:
                    self._error(e)
                except Exception:  # noqa: BLE001
                    log.exception("health failed")
                    self._send(500, {"status": "error"})
            else:
                self._error(ApiError(404, "not_found", "not found"))

        def do_POST(self):
            path = self.path.split("?")[0].rstrip("/")
            t0 = time.monotonic()
            try:
                if path not in ("/v1/audio/transcriptions", "/v1/audio/voiceprints", "/v1/images/ocr"):
                    raise ApiError(404, "not_found", "not found")
                try:
                    length = int(self.headers.get("Content-Length") or "-1")
                except ValueError:
                    length = -1
                if length < 0:
                    raise ApiError(411, "invalid_request", "Content-Length required")
                if length > cfg.max_upload:
                    raise ApiError(413, "too_large", "request too large")
                body = self.rfile.read(length)
                fields, files = parse_form(self.headers.get("Content-Type", ""), body)
                del body
                if path.endswith("transcriptions"):
                    out = adapter.transcriptions(fields, files)
                elif path.endswith("ocr"):
                    out = adapter.ocr(fields, files)
                else:
                    out = adapter.voiceprints(fields, files)
                self._send(200, out)
            except ApiError as e:
                log.warning("%s -> %d %s: %s (%.1fs)", path, e.status, e.code, e.message, time.monotonic() - t0)
                self.close_connection = True
                self._error(e)
            except Exception:  # noqa: BLE001
                log.exception("%s failed", path)
                self.close_connection = True
                self._error(ApiError(500, "internal_error", "internal error"))

    return Handler


def main() -> None:
    logging.basicConfig(level=os.environ.get("LOG_LEVEL", "INFO"), format="%(asctime)s %(levelname)s %(name)s %(message)s")
    cfg = Config()
    adapter = Adapter(cfg)
    if _env_bool("PRELOAD_SPEAKER_MODELS", True):
        log.info("speaker models loaded, dim=%d", adapter.speakers().dim)
    server = ThreadingHTTPServer(("0.0.0.0", cfg.port), make_handler(adapter))
    server.daemon_threads = True
    log.info("listening on :%d (denoise=%s asr=%s default_language=%s)", cfg.port, cfg.denoise_url, cfg.asr_url, cfg.default_language)
    server.serve_forever()


if __name__ == "__main__":
    main()
