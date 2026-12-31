-- 转写的人工修订（2026-12-24）：分析员修改音频转写的文字和说话人，保存为修订版本；模型引擎按修订重新翻译、抽取。
-- 修订有效期间重新处理也按修订进行；明确重新转写（非修订流水线写入新结果）后修订失效（superseded_at）。
CREATE TABLE da_transcript_revision (
  id             VARCHAR(40)  PRIMARY KEY,
  org_id         VARCHAR(32)  NOT NULL,
  asset_id       VARCHAR(40)  NOT NULL REFERENCES da_asset(id),
  version        INT          NOT NULL,
  segments       JSONB        NOT NULL,
  edited_seqs    INT[]        NOT NULL,
  reason         VARCHAR(500) NOT NULL,
  created_by     VARCHAR(40)  NOT NULL,
  created_at     TIMESTAMPTZ  NOT NULL,
  superseded_at  TIMESTAMPTZ,
  UNIQUE (asset_id, version)
);
CREATE INDEX ix_transcript_revision_asset ON da_transcript_revision (asset_id, version DESC);
ALTER TABLE da_transcript_revision ENABLE ROW LEVEL SECURITY;
CREATE POLICY da_transcript_revision_select ON da_transcript_revision FOR SELECT USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
CREATE POLICY da_transcript_revision_insert ON da_transcript_revision FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
CREATE POLICY da_transcript_revision_update ON da_transcript_revision FOR UPDATE USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true)) WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE ON da_transcript_revision TO ${app_role};

-- 证据的类别：machine 机器处理融合写入（重新处理后被新结果取代时作废），manual 分析员手工添加，speaker 说话人身份确认。
ALTER TABLE gr_evidence ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'machine' CHECK (kind IN ('machine', 'manual', 'speaker'));
UPDATE gr_evidence SET kind = 'speaker' WHERE id IN (SELECT unnest(evidence_ids) FROM da_speaker_identity);
