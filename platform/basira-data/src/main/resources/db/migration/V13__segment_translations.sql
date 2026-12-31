-- 段落的多语言译文（2026-12-22）：{"zh": "...", "en": "...", "ar": "..."}。处理流水线同时翻译成中文、英文、阿拉伯文，
-- 前端按界面语言选用。translation / translation_lang 保留为主译文（第一个目标语言），兼容旧的读取方。
ALTER TABLE da_segment ADD COLUMN translations JSONB;
ALTER TABLE da_segment ADD CONSTRAINT ck_segment_translations CHECK (translations IS NULL OR jsonb_typeof(translations) = 'object');
UPDATE da_segment SET translations = jsonb_build_object(translation_lang, translation)
WHERE translation IS NOT NULL AND translation_lang IS NOT NULL AND translations IS NULL;
