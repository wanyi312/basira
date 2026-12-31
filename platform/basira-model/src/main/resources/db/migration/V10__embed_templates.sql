-- 向量模型的输入模板（《模型引擎服务详细设计》16.11）：查询和文档分别套用，{text} 为原文。
-- 例如 Qwen3-Embedding 的查询需要 "Instruct: <任务说明>\nQuery: {text}"，文档不加前缀；E5 系列用 "query: {text}" / "passage: {text}"。
ALTER TABLE me_provider ADD COLUMN query_template TEXT;
ALTER TABLE me_provider ADD COLUMN document_template TEXT;
ALTER TABLE me_provider ADD CONSTRAINT ck_provider_templates CHECK (
  (query_template IS NULL OR (position('{text}' IN query_template) > 0 AND length(query_template) <= 2000))
  AND (document_template IS NULL OR (position('{text}' IN document_template) > 0 AND length(document_template) <= 2000)));
