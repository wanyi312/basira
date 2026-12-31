-- 新闻配图的文字识别（2026-12-24）：信源采集时随原始记录保存配图，文本读取给出 ocr_images，可选的 ocr 步骤识别后把
-- 文字接在正文之后（段落 origin=ocr_image）。没有配图的条目 ocr 步骤直接通过，不调用提供方；没有配置 OCR 提供方时跳过。
UPDATE me_pipeline SET status = 'RETIRED' WHERE code IN ('text.news', 'text.osint') AND org_id IS NULL AND status = 'PUBLISHED';
INSERT INTO me_pipeline (id, code, version, org_id, applies_to, definition, status, created_at, created_by) VALUES
  ('PL-TEXT-NEWS-2', 'text.news', 2, NULL, ARRAY['news', 'search'], '{"steps": [
     {"id": "load", "capability": "text.load"},
     {"id": "ocr", "capability": "ocr", "depends_on": ["load"], "optional": true},
     {"id": "lang", "capability": "lang.detect", "depends_on": ["ocr"]},
     {"id": "translate", "capability": "translate", "depends_on": ["lang"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["lang"], "optional": true}]}', 'PUBLISHED', now(), 'system'),
  ('PL-TEXT-OSINT-2', 'text.osint', 2, NULL, ARRAY['osint'], '{"steps": [
     {"id": "load", "capability": "text.load"},
     {"id": "ocr", "capability": "ocr", "depends_on": ["load"], "optional": true},
     {"id": "lang", "capability": "lang.detect", "depends_on": ["ocr"]},
     {"id": "translate", "capability": "translate", "depends_on": ["lang"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["lang"], "optional": true}]}', 'PUBLISHED', now(), 'system');
