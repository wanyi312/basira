-- 说话人身份确认（2026-12-23）：分析员把某条录音的说话人（按标签）确认为声纹候选中的某个实体。
-- 单独存放，不随重新处理被取代；重新处理后该说话人的候选里不再有这个实体时，读取时标为“待复核”。
-- 撤销保留记录（REVOKED），同一说话人同时只有一条有效确认。
CREATE TABLE da_speaker_identity (
  id              VARCHAR(40)  PRIMARY KEY,
  org_id          VARCHAR(32)  NOT NULL,
  asset_id        VARCHAR(40)  NOT NULL REFERENCES da_asset(id),
  label           VARCHAR(32)  NOT NULL,
  entity_id       VARCHAR(40)  NOT NULL,
  entity_label    VARCHAR(500) NOT NULL,
  voiceprint_id   VARCHAR(40),
  score           DOUBLE PRECISION,
  reason          VARCHAR(500) NOT NULL,
  status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'REVOKED')),
  confirmed_by    VARCHAR(40)  NOT NULL,
  confirmed_at    TIMESTAMPTZ  NOT NULL,
  revoked_by      VARCHAR(40),
  revoked_at      TIMESTAMPTZ,
  revoke_reason   VARCHAR(500)
);
CREATE UNIQUE INDEX ux_speaker_identity_active ON da_speaker_identity (asset_id, label) WHERE status = 'ACTIVE';

ALTER TABLE da_speaker_identity ENABLE ROW LEVEL SECURITY;
CREATE POLICY da_speaker_identity_org_select ON da_speaker_identity FOR SELECT USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
CREATE POLICY da_speaker_identity_org_insert ON da_speaker_identity FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
CREATE POLICY da_speaker_identity_org_update ON da_speaker_identity FOR UPDATE USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true)) WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE ON da_speaker_identity TO ${app_role};
