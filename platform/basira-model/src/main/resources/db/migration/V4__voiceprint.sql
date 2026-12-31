-- 声纹库（设计第 6 章）：本服务只保存声纹向量和样本出处，比对在本服务内完成。
-- 向量用 AES-GCM 加密保存（密钥来自环境变量，不在库里）；按组织隔离，不建立公共声纹库。
-- 不同引擎的向量不能混用：engine 记录提取时的模型；换引擎后用样本出处（素材 + 时间范围）重新提取。
CREATE TABLE me_voiceprint (
  id             VARCHAR(40)  PRIMARY KEY,
  org_id         VARCHAR(32)  NOT NULL,
  entity_id      VARCHAR(40)  NOT NULL,
  label          VARCHAR(200) NOT NULL,
  engine         VARCHAR(128) NOT NULL,
  provider_id    VARCHAR(40)  NOT NULL,
  dims           INT          NOT NULL,
  vector         BYTEA        NOT NULL,
  sample         JSONB        NOT NULL,          -- {"asset_id", "segments": [{"start_ms", "end_ms"}], "speaker_label"}
  duration_ms    BIGINT       NOT NULL,
  status         VARCHAR(10)  NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED')),
  enrolled_by    VARCHAR(40)  NOT NULL,
  enrolled_at    TIMESTAMPTZ  NOT NULL,
  reextracted_at TIMESTAMPTZ,
  revoked_by     VARCHAR(40),
  revoked_at     TIMESTAMPTZ,
  revoke_reason  TEXT,
  version        INT          NOT NULL DEFAULT 1
);
CREATE INDEX ix_voiceprint_org_engine ON me_voiceprint (org_id, engine) WHERE status = 'ACTIVE';
CREATE INDEX ix_voiceprint_entity ON me_voiceprint (org_id, entity_id);

ALTER TABLE me_voiceprint ENABLE ROW LEVEL SECURITY;
ALTER TABLE me_voiceprint FORCE ROW LEVEL SECURITY;
CREATE POLICY me_voiceprint_org_select ON me_voiceprint FOR SELECT USING (org_id = current_setting('app.org_id', true));
CREATE POLICY me_voiceprint_org_insert ON me_voiceprint FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY me_voiceprint_org_update ON me_voiceprint FOR UPDATE USING (org_id = current_setting('app.org_id', true))
  WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY me_voiceprint_org_delete ON me_voiceprint FOR DELETE USING (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE, DELETE ON me_voiceprint TO ${app_role};

-- 换引擎后需要重新提取的组织（只返回组织编号和条数）
CREATE FUNCTION me_voiceprint_stale_orgs(current_engine varchar) RETURNS TABLE (org_id varchar, stale bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT v.org_id, count(*) FROM me_voiceprint v WHERE v.status = 'ACTIVE' AND v.engine <> current_engine GROUP BY v.org_id
$$;
GRANT EXECUTE ON FUNCTION me_voiceprint_stale_orgs(varchar) TO ${app_role};

-- 音频默认流水线第 2 版：增加说话人分离和声纹（都是可选步骤；没有配置提供方时跳过）
UPDATE me_pipeline SET status = 'RETIRED' WHERE code = 'audio.default' AND org_id IS NULL AND status = 'PUBLISHED';
INSERT INTO me_pipeline (id, code, version, org_id, applies_to, definition, status, created_at, created_by) VALUES
  ('PL-AUDIO-2', 'audio.default', 2, NULL, ARRAY['audio'], '{"steps": [
     {"id": "asr", "capability": "asr"},
     {"id": "diarize", "capability": "diarize", "optional": true},
     {"id": "voiceprint", "capability": "voiceprint.extract", "depends_on": ["diarize"], "optional": true},
     {"id": "translate", "capability": "translate", "depends_on": ["asr"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["asr"], "optional": true}]}', 'PUBLISHED', now(), 'system');

-- 新能力的“允许外部处理公开数据”开关（与其他能力一致，默认允许；系统管理员可关闭）
INSERT INTO me_capability_setting (capability, external_public_allowed, updated_at, updated_by) VALUES
  ('diarize', true, now(), 'system'), ('voiceprint.extract', true, now(), 'system')
ON CONFLICT (capability) DO NOTHING;
