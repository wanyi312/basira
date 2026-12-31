"""音频适配服务测试：远端降噪 / 转写用本地桩服务代替；说话人模型存在时（镜像内）跑真实模型。

    python -I -m unittest discover -s tests -t .      （在 basira-audio-adapter 目录下）
"""
import json
import math
import os
import shutil
import struct
import sys
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app"))
import audio_adapter as aa  # noqa: E402


class Upstream:
    """降噪服务 + 转写引擎的桩。"""

    def __init__(self):
        self.denoise_inputs, self.asr_requests = [], []
        self.pending = {}          # task -> 还要返回几次 202
        self.asr_reply = None
        self.denoise_submit_status = 202
        self.ocr_requests, self.ocr_reply = [], None
        up = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def _send(self, status, body, headers=None):
                data = body if isinstance(body, bytes) else json.dumps(body).encode()
                self.send_response(status)
                for k, v in (headers or {}).items():
                    self.send_header(k, v)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                if self.path == "/api/v1/denoise":
                    fields, files = aa.parse_form(self.headers["Content-Type"], body)
                    up.denoise_inputs.append((fields, files))
                    if up.denoise_submit_status != 202:
                        return self._send(up.denoise_submit_status, {"detail": "bad"})
                    task = f"t{len(up.denoise_inputs)}"
                    up.pending[task] = 1
                    return self._send(202, {"task_id": task})
                if self.path == "/tuling/uocr/v2/recognize":
                    fields, files = aa.parse_form(self.headers["Content-Type"], body)
                    up.ocr_requests.append((fields, files))
                    if up.ocr_reply is not None:
                        return self._send(200, up.ocr_reply)
                    # 行、块的顺序故意打乱：适配服务按块的位置排成阅读顺序
                    result = {"category": "atlas.mix", "version": "4.1.1", "pages": [{"width": 900, "height": 700, "angle": 0.1,
                              "blocks": [{"id": 1, "coord": [{"x": 4, "y": 80}, {"x": 800, "y": 80}, {"x": 800, "y": 140}, {"x": 4, "y": 140}],
                                          "line_ids": [3, 0]},
                                         {"id": 0, "coord": [{"x": 4, "y": 7}, {"x": 279, "y": 9}, {"x": 279, "y": 50}, {"x": 4, "y": 48}],
                                          "line_ids": [2]}],
                              "lines": [{"id": 0, "content": "from Djibouti.", "conf": 0.9},
                                        {"id": 1, "content": "Footnote 1", "conf": 0.5,
                                         "coord": [{"x": 4, "y": 600}, {"x": 90, "y": 600}, {"x": 90, "y": 620}, {"x": 4, "y": 620}]},
                                        {"id": 2, "content": "Air Activity Note", "conf": 1.0},
                                        {"id": 3, "content": "A transport aircraft landed after a flight", "conf": 0.8},
                                        {"id": 4, "content": "   ", "conf": 0.1}]}]}
                    return self._send(200, {"state": {"code": 0, "success": True, "ok": 1, "failed": None},
                                            "body": json.dumps(result)})
                if self.path == "/tuling/asrc/v3/process":
                    req = json.loads(body)
                    up.asr_requests.append(req)
                    return self._send(200, up.asr_reply or {
                        "aid": req["audio"]["aid"], "state": {"code": 0, "success": True},
                        "lattices": [{"spk": 0, "begin": 1200, "end": 2500, "onebest": " second."},
                                     {"spk": 0, "begin": 50, "end": 1000, "onebest": "First sentence."},
                                     {"spk": 0, "begin": 2600, "end": 2700, "onebest": "  "}]})
                self._send(404, {})

            def do_GET(self):
                parts = self.path.split("/")
                if len(parts) == 6 and parts[4] and parts[5] == "download":
                    task = parts[4]
                    if task not in up.pending:
                        return self._send(404, {"code": "NOT_FOUND"})
                    if up.pending[task] > 0:
                        up.pending[task] -= 1
                        return self._send(202, {"status": "processing"}, {"Retry-After": "0"})
                    idx = int(task[1:]) - 1
                    return self._send(200, up.denoise_inputs[idx][1]["file"])
                if self.path in ("/health", "/tuling/asrc/v3/pool"):
                    return self._send(200, {"status": "ok"})
                self._send(404, {})

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_port}"


class FakeSpeakers:
    dim = 3

    def __init__(self):
        self.embedded = []

    def diarize(self, pcm, num):
        return [{"speaker": "S1", "start_ms": 0, "end_ms": 600}, {"speaker": "S2", "start_ms": 700, "end_ms": 1000}]

    def embed(self, pcm):
        self.embedded.append(len(pcm))
        return [1.0, 0.0, 0.0]


def multipart(fields, file_bytes, boundary="XyZ"):
    out = b""
    for k, v in fields.items():
        out += f"--{boundary}\r\nContent-Disposition: form-data; name=\"{k}\"\r\n\r\n{v}\r\n".encode()
    out += (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.mp3\"\r\n"
            "Content-Type: application/octet-stream\r\n\r\n").encode() + file_bytes + f"\r\n--{boundary}--\r\n".encode()
    return f"multipart/form-data; boundary={boundary}", out


def tone(seconds, freq=440.0):
    n = int(seconds * aa.SAMPLE_RATE)
    return b"".join(struct.pack("<h", int(8000 * math.sin(2 * math.pi * freq * i / aa.SAMPLE_RATE))) for i in range(n))


class AdapterTest(unittest.TestCase):
    def setUp(self):
        self.up = Upstream()
        os.environ.update({"DENOISE_URL": self.up.url, "ASR_URL": self.up.url, "OCR_URL": self.up.url,
                           "DENOISE_URL_FOR_ENGINE": "http://engine-side:8090"})
        self.cfg = aa.Config()
        self.speakers = FakeSpeakers()
        self.adapter = aa.Adapter(self.cfg, speakers=self.speakers)
        self.orig_to_pcm = aa.to_pcm
        aa.to_pcm = lambda cfg, data: data  # 测试里直接把输入当 PCM
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), aa.make_handler(self.adapter))
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.base = f"http://127.0.0.1:{self.server.server_port}"

    def tearDown(self):
        aa.to_pcm = self.orig_to_pcm
        self.server.shutdown()
        self.server.server_close()
        self.up.server.shutdown()
        self.up.server.server_close()

    def post(self, path, fields, data):
        ctype, body = multipart(fields, data)
        req = urllib.request.Request(self.base + path, body, {"Content-Type": ctype})
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def test_transcription_denoises_first_and_passes_language(self):
        pcm = tone(3.0)
        st, out = self.post("/v1/audio/transcriptions", {"model": "m", "response_format": "verbose_json", "language": "zh-CN"}, pcm)
        self.assertEqual(200, st, out)
        # 先降噪：降噪服务收到裸 PCM，要求输出 PCM
        fields, files = self.up.denoise_inputs[0]
        self.assertEqual("pcm", fields["output_format"])
        self.assertEqual(pcm, files["file"])
        # 再转写：音频地址是降噪结果（引擎侧地址），语种映射成引擎语种名
        req = self.up.asr_requests[0]
        self.assertEqual("http://engine-side:8090/api/v1/denoise/t1/download", req["audio"]["uri"])
        self.assertEqual((16, 16000, 1), (req["audio"]["bits"], req["audio"]["rate"], req["audio"]["chnl"]))
        self.assertEqual("chinese", req["property"]["srec_param_isUseAdaptor_LanguageType"])
        self.assertEqual("zh", out["language"])
        self.assertAlmostEqual(3.0, out["duration"], places=2)
        self.assertEqual([{"id": 0, "start": 0.05, "end": 1.0, "text": "First sentence."},
                          {"id": 1, "start": 1.2, "end": 2.5, "text": "second."}], out["segments"])
        self.assertEqual("First sentence.second.", out["text"])

    def test_missing_and_unsupported_language(self):
        # 没有语种不能猜（引擎会按英语静默转写），报 language_required
        st, out = self.post("/v1/audio/transcriptions", {"model": "m"}, tone(1))
        self.assertEqual(400, st)
        self.assertEqual("language_required", out["error"]["code"])
        st, out = self.post("/v1/audio/transcriptions", {"model": "m", "language": "fr"}, tone(1))
        self.assertEqual(400, st)
        self.assertEqual("unsupported_language", out["error"]["code"])
        self.assertEqual(0, len(self.up.denoise_inputs))  # 语种不合格时不占用降噪服务
        for code, name in (("ru", "russian"), ("fa", "persian"), ("ur", "urdu")):
            st, out = self.post("/v1/audio/transcriptions", {"model": "m", "language": code}, tone(1))
            self.assertEqual(200, st)
            self.assertEqual(name, self.up.asr_requests[-1]["property"]["srec_param_isUseAdaptor_LanguageType"])

    def test_configured_default_language(self):
        os.environ["DEFAULT_LANGUAGE"] = "ar"
        try:
            self.cfg = aa.Config()
        finally:
            del os.environ["DEFAULT_LANGUAGE"]
        self.assertEqual(("ar", "arabic"), aa.engine_language(self.cfg, None))

    def test_no_speech_is_empty_and_engine_error_is_502(self):
        self.up.asr_reply = {"lattices": [], "state": {"code": 31003, "failed": "无效语音"}}
        st, out = self.post("/v1/audio/transcriptions", {"model": "m", "language": "en"}, tone(1))
        self.assertEqual((200, []), (st, out["segments"]))
        self.up.asr_reply = {"lattices": [], "state": {"code": 10039, "failed": "download file error"}}
        st, out = self.post("/v1/audio/transcriptions", {"model": "m", "language": "en"}, tone(1))
        self.assertEqual(502, st)
        self.assertEqual("asr_failed", out["error"]["code"])

    def test_denoise_failure_is_502(self):
        self.up.denoise_submit_status = 422
        st, out = self.post("/v1/audio/transcriptions", {"model": "m", "language": "en"}, tone(1))
        self.assertEqual(502, st)
        self.assertEqual("denoise_failed", out["error"]["code"])
        self.assertEqual([], self.up.asr_requests)

    def test_diarization(self):
        st, out = self.post("/v1/audio/transcriptions", {"model": "m", "response_format": "diarized_json"}, tone(1))
        self.assertEqual(200, st, out)
        self.assertEqual([("S1", 0.0, 0.6), ("S2", 0.7, 1.0)], [(s["speaker"], s["start"], s["end"]) for s in out["segments"]])
        self.assertEqual([], self.up.denoise_inputs)  # 默认不为说话人分离再降噪一次
        st, out = self.post("/v1/audio/transcriptions", {"model": "m", "response_format": "diarized_json", "num_speakers": "99"}, tone(1))
        self.assertEqual(400, st)

    def test_voiceprints_per_speaker(self):
        segs = json.dumps([{"speaker": "A", "start_ms": 0, "end_ms": 1000}, {"speaker": "B", "start_ms": 1000, "end_ms": 1200},
                           {"speaker": "A", "start_ms": 2000, "end_ms": 2500}])
        st, out = self.post("/v1/audio/voiceprints", {"model": "m", "segments": segs}, tone(3))
        self.assertEqual(200, st, out)
        self.assertEqual(["A"], [s["speaker"] for s in out["speakers"]])  # B 只有 200 ms，不提取
        self.assertEqual(1500, out["speakers"][0]["duration_ms"])
        self.assertEqual([1500 * 32], self.speakers.embedded)
        st, out = self.post("/v1/audio/voiceprints", {"model": "m", "segments": "[]"}, tone(1))
        self.assertEqual(400, st)

    def test_speaker_audio_cap_and_bounds(self):
        pcm = tone(10)
        got = aa.speaker_audio(pcm, [{"speaker": "A", "start_ms": 0, "end_ms": 4000}, {"speaker": "A", "start_ms": 5000, "end_ms": 99000}], 6)
        chunk, ms = got["A"]
        self.assertEqual(6000, ms)
        self.assertEqual(pcm[:4000 * 32] + pcm[5000 * 32:7000 * 32], chunk)

    def test_bad_requests(self):
        req = urllib.request.Request(self.base + "/v1/audio/transcriptions", b"{}", {"Content-Type": "application/json"})
        with self.assertRaises(urllib.error.HTTPError) as e:
            urllib.request.urlopen(req, timeout=10)
        self.assertEqual(400, e.exception.code)
        st, out = self.post("/v1/other", {}, b"x")
        self.assertEqual(404, st)

    def test_health(self):
        with urllib.request.urlopen(self.base + "/health?deep=1", timeout=10) as r:
            self.assertEqual({"status": "ok", "denoise": "ok", "asr": "ok", "ocr": "ok", "speaker_model_dim": 3}, json.loads(r.read()))

    def test_ocr_returns_blocks_in_reading_order(self):
        png = b"\x89PNG\r\n\x1a\n" + b"0" * 100
        st, out = self.post("/v1/images/ocr", {"model": "uocr"}, png)
        self.assertEqual(200, st, out)
        self.assertEqual("uocr-atlas.mix", out["model"])
        blocks = out["pages"][0]["blocks"]
        self.assertEqual([["Air Activity Note"], ["A transport aircraft landed after a flight", "from Djibouti."], ["Footnote 1"]],
                         [b["lines"] for b in blocks])
        self.assertEqual(0.85, blocks[1]["confidence"])
        fields, files = self.up.ocr_requests[0]
        self.assertEqual("atlas.mix", fields["category"])
        self.assertTrue(fields["trackId"])
        self.assertEqual(png, files["picFile"])

    def test_ocr_errors(self):
        st, out = self.post("/v1/images/ocr", {}, b"GIF89a....")
        self.assertEqual((400, "unsupported_image"), (st, out["error"]["code"]))
        self.up.ocr_reply = {"state": {"code": 1, "success": False, "ok": 0, "failed": "engine busy"}, "body": None}
        st, out = self.post("/v1/images/ocr", {}, b"\xff\xd8\xff" + b"0" * 10)
        self.assertEqual((502, "ocr_failed"), (st, out["error"]["code"]))
        self.assertIn("engine busy", out["error"]["message"])
        # 空白页：引擎返回成功但 body 为空
        self.up.ocr_reply = {"state": {"code": 0, "success": True, "ok": 1, "failed": None}, "body": ""}
        st, out = self.post("/v1/images/ocr", {}, b"\xff\xd8\xff" + b"0" * 10)
        self.assertEqual((200, []), (st, out["pages"]))
        self.cfg.ocr_max_bytes = 5
        st, out = self.post("/v1/images/ocr", {}, b"\xff\xd8\xff" + b"0" * 10)
        self.assertEqual(413, st)


@unittest.skipUnless(shutil.which("ffmpeg"), "ffmpeg not installed")
class FfmpegTest(unittest.TestCase):
    def test_wav_44k_stereo_is_resampled_to_16k_mono(self):
        cfg = aa.Config()
        n = 44100
        frames = b"".join(struct.pack("<hh", int(8000 * math.sin(2 * math.pi * 440 * i / 44100)), 0) for i in range(n))
        header = (b"RIFF" + struct.pack("<I", 36 + len(frames)) + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, 2, 44100, 44100 * 4, 4, 16)
                  + b"data" + struct.pack("<I", len(frames)))
        pcm = aa.to_pcm(cfg, header + frames)
        self.assertAlmostEqual(1.0, len(pcm) / aa.BYTES_PER_SECOND, places=2)
        with self.assertRaises(aa.ApiError) as e:
            aa.to_pcm(cfg, b"not audio at all")
        self.assertEqual("invalid_audio", e.exception.code)


@unittest.skipUnless(os.path.exists(os.environ.get("EMBEDDING_MODEL", "/models/embedding.onnx")), "speaker models not present")
class RealSpeakerModelTest(unittest.TestCase):
    def test_models_load_and_embed(self):
        sp = aa.Speakers(aa.Config())
        self.assertEqual(192, sp.dim)
        v = sp.embed(tone(2, 220) + tone(2, 330))
        self.assertAlmostEqual(1.0, math.sqrt(sum(x * x for x in v)), places=3)
        self.assertIsInstance(sp.diarize(tone(3), None), list)

    def test_speaker_work_does_not_block_the_server_process(self):
        # sherpa-onnx 计算时不释放 GIL；放在工作进程里，主进程（健康检查、其他请求）不受影响
        import time
        sp = aa.Speakers(aa.Config())
        noise = bytes((i * 7919 + (i >> 3) * 31) % 256 for i in range(30 * aa.BYTES_PER_SECOND))
        t = threading.Thread(target=sp.diarize, args=(noise, None))
        t.start()
        worst, last = 0.0, time.monotonic()
        while t.is_alive():
            time.sleep(0.01)
            now = time.monotonic()
            worst, last = max(worst, now - last), now
        t.join()
        self.assertLess(worst, 0.5)


if __name__ == "__main__":
    unittest.main()
