-- 人工修订转写后重新处理音频（2026-12-24）：读取数据服务中的有效修订（transcript.load）代替语音转写，重新翻译、抽取实体和关系、
-- 生成向量；说话人和声音相似的候选沿用修订前的结果。不按素材类型自动选用（applies_to 为空）：转写有有效修订的音频重新处理时
-- 由作业服务选用，也可以明确指定。
INSERT INTO me_pipeline (id, code, version, org_id, applies_to, definition, status, created_at, created_by) VALUES
  ('PL-AUDIO-EDITED-1', 'audio.edited', 1, NULL, ARRAY[]::varchar[], '{"steps": [
     {"id": "transcript", "capability": "transcript.load"},
     {"id": "translate", "capability": "translate", "depends_on": ["transcript"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["transcript"], "optional": true}]}', 'PUBLISHED', now(), 'system');

-- 内置能力：读取人工修订的转写
INSERT INTO me_provider (id, capability, name, kind, api_style, network, max_classification, model_name, model_version,
  priority, timeout_base_ms, concurrency, status, updated_at, updated_by) VALUES
  ('BUILTIN-TRANSCRIPT', 'transcript.load', '读取人工修订的转写', 'LOCAL', 'BUILTIN', 'INTERNAL', 'SECRET', 'builtin', '1', 0, 30000, 16, 'ACTIVE', now(), 'system');
