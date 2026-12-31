-- 内置文本提取支持 PDF、Word（待确认问题第 43 项）。
UPDATE me_provider SET name = '文档文本提取（纯文本、PDF、Word）', model_name = 'doc-extract', model_version = '2', timeout_base_ms = 120000
WHERE id = 'BUILTIN-TEXT-EXTRACT';
