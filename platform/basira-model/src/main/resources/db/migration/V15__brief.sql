-- AI 研判摘要（doc/融合研判工作台与AI研判摘要设计.md 2.1、10.2）：新能力 brief。
-- 问答记录允许 kind = 'brief'；复制报告起草的内部提供方（只复制凭据引用）。外部提供方不复制：研判汇总组织数据，只用内部提供方。
ALTER TABLE me_copilot_turn DROP CONSTRAINT IF EXISTS me_copilot_turn_kind_check;
ALTER TABLE me_copilot_turn ADD CONSTRAINT me_copilot_turn_kind_check CHECK (kind IN ('copilot', 'draft', 'brief'));

INSERT INTO me_provider (id, capability, name, kind, api_style, network, max_classification, endpoint, credential_ref, model_name,
                         model_version, model_family, priority, weight, rollout_percent, timeout_base_ms, rtf, concurrency, status,
                         version, updated_at, updated_by, usage, rpm_limit, tpm_limit, extra_params, query_template, document_template)
SELECT 'PRV-BR-' || substr(id, 5, 33), 'brief', name, kind, api_style, network, max_classification, endpoint, credential_ref, model_name,
       model_version, model_family, priority, weight, rollout_percent, timeout_base_ms, rtf, concurrency, status,
       1, now(), 'system', usage, rpm_limit, tpm_limit, extra_params, query_template, document_template
FROM me_provider WHERE capability = 'draft' AND network = 'INTERNAL' AND kind = 'HTTP'
ON CONFLICT (id) DO NOTHING;

INSERT INTO me_capability_setting (capability, external_public_allowed, updated_at, updated_by)
VALUES ('brief', false, now(), 'system') ON CONFLICT (capability) DO NOTHING;
