-- 事实检测（doc/事实检测设计.md）：新能力 factcheck。上线即可用：复制现有摘要能力的内部提供方（只复制凭据引用），
-- 以后可在管理端单独调整。外部提供方不复制：事实检测汇总多篇报道，组织数据只用内部提供方。
INSERT INTO me_provider (id, capability, name, kind, api_style, network, max_classification, endpoint, credential_ref, model_name,
                         model_version, model_family, priority, weight, rollout_percent, timeout_base_ms, rtf, concurrency, status,
                         version, updated_at, updated_by, usage, rpm_limit, tpm_limit, extra_params, query_template, document_template)
SELECT 'PRV-FC-' || substr(id, 5, 33), 'factcheck', name, kind, api_style, network, max_classification, endpoint, credential_ref, model_name,
       model_version, model_family, priority, weight, rollout_percent, timeout_base_ms, rtf, concurrency, status,
       1, now(), 'system', usage, rpm_limit, tpm_limit, extra_params, query_template, document_template
FROM me_provider WHERE capability = 'summarize' AND network = 'INTERNAL' AND kind = 'HTTP'
ON CONFLICT (id) DO NOTHING;

INSERT INTO me_capability_setting (capability, external_public_allowed, updated_at, updated_by)
VALUES ('factcheck', false, now(), 'system') ON CONFLICT (capability) DO NOTHING;
