-- 段落的文字来源（2026-12-24）：text 文字层或正文，ocr 扫描页识别，ocr_image 图片中的文字（文档插图、新闻配图）。
-- 旧数据为空，按 text 处理。
ALTER TABLE da_segment ADD COLUMN origin VARCHAR(16);
