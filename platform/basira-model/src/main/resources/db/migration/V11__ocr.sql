-- 文字识别（OCR）：扫描版 PDF 中没有文本层的页、上传的图片（JPEG、PNG、TIFF）渲染成图片交给 OCR 提供方识别。
-- ocr 步骤是可选的：没有配置提供方时跳过，扫描件仍以 NO_TEXT 失败（与之前一致）；有文本层的文档该步骤直接通过。
UPDATE me_pipeline SET status = 'RETIRED' WHERE code = 'document.default' AND org_id IS NULL AND status = 'PUBLISHED';
INSERT INTO me_pipeline (id, code, version, org_id, applies_to, definition, status, created_at, created_by) VALUES
  ('PL-DOCUMENT-2', 'document.default', 2, NULL, ARRAY['document'], '{"steps": [
     {"id": "extract", "capability": "text.extract"},
     {"id": "ocr", "capability": "ocr", "depends_on": ["extract"], "optional": true},
     {"id": "lang", "capability": "lang.detect", "depends_on": ["ocr"]},
     {"id": "translate", "capability": "translate", "depends_on": ["lang"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["lang"], "optional": true}]}', 'PUBLISHED', now(), 'system'),
  ('PL-IMAGE-1', 'image.default', 1, NULL, ARRAY['image'], '{"steps": [
     {"id": "extract", "capability": "text.extract"},
     {"id": "ocr", "capability": "ocr", "depends_on": ["extract"], "optional": true},
     {"id": "lang", "capability": "lang.detect", "depends_on": ["ocr"]},
     {"id": "translate", "capability": "translate", "depends_on": ["lang"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["lang"], "optional": true}]}', 'PUBLISHED', now(), 'system');

UPDATE me_provider SET name = '文档文本提取（纯文本、PDF、Word、图片）', model_version = '3' WHERE id = 'BUILTIN-TEXT-EXTRACT';

INSERT INTO me_capability_setting (capability, external_public_allowed, updated_at, updated_by) VALUES
  ('ocr', true, now(), 'system')
ON CONFLICT (capability) DO NOTHING;
