-- Word 文档的 MIME 类型有 71 个字符，超过原来的 64，校验时写入失败（上传一直停在“上传中”）
ALTER TABLE src_upload ALTER COLUMN detected_type TYPE VARCHAR(128);
