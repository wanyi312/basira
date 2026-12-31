# 字体目录

构建 `jre-fonts` 基础镜像前，把中文字体放到这里（文件名固定，Helm values 按这个名字配置）：

| 文件 | 来源 | 说明 |
| --- | --- | --- |
| `NotoSansSC-Regular.ttf` | Noto Sans SC（SIL Open Font License），使用 TrueType 轮廓的静态版本 | 报告 PDF、水印的中文 |

字体与 CPU 架构无关，amd64 和 arm64 镜像使用同一份文件。阿拉伯文、拉丁文字体由 Dockerfile 从 Ubuntu 软件包复制，不需要放在这里。
`build-images.sh` 在缺少这个文件时停止，避免出一个中文显示为空白的镜像。

## 取得字体的方法（2026-12-16 在验证服务器上使用）

国内服务器访问 Google Fonts、GitHub、jsDelivr 很慢，而 Ubuntu 镜像站上的 Noto Sans CJK 是 CFF 轮廓（PDFBox 不能嵌入）。可以把它转换为 TrueType 轮廓：

1. 从 Ubuntu 镜像站（如 `https://mirrors.huaweicloud.com/ubuntu-ports/pool/main/f/fonts-noto-cjk/`）下载 `fonts-noto-cjk_*_all.deb`，用 `dpkg-deb -x` 解出 `NotoSansCJK-Regular.ttc`。
2. 用 fontTools（`pip install fonttools`）取出其中 “Noto Sans CJK SC” 一款，用 `Cu2QuPen` 把三次曲线转成二次曲线写入 `glyf` 表，删除 `CFF ` 表，保存为 `NotoSansSC-Regular.ttf`（约 19 MB，44810 个字符）。

字形与 Noto Sans SC 相同（同一设计）。注意 Google Fonts 的 CSS 接口对中文只返回子集（几十 KB），不能用。
