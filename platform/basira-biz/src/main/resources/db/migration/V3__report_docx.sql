-- 签发时同时生成 Word（待确认问题第 41 项）。之前签发的报告没有 Word
ALTER TABLE biz_report_snapshot ADD COLUMN docx BYTEA, ADD COLUMN docx_sha256 CHAR(64);
