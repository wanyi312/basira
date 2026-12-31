# basira-audio-adapter

音频适配服务：把语音转写（远端降噪 + 远端转写引擎）、说话人分离、声纹提取统一成模型引擎使用的 OpenAI 兼容协议；
同时适配图文识别引擎（`POST /v1/images/ocr`，环境变量 `OCR_URL`，未配置时返回 503），返回按阅读顺序排列的版面块。
设计见 `doc/模型引擎服务详细设计.md` 16.13，部署见 `doc/部署与运维设计.md` 13。

- 代码：`app/audio_adapter.py`（标准库 + numpy + sherpa-onnx，音频解码用 ffmpeg）
- 测试：`python3 -I tests/test_adapter.py`（远端服务用桩；ffmpeg / 说话人模型不存在时跳过对应用例，镜像构建时全部运行）
- 镜像：`Dockerfile`，两种架构同一个 Dockerfile
