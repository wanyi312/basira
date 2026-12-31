-- 说话人（模型引擎 6、14）：说话人分离得到的说话人，以及声纹库中声音相似的候选。
-- 候选只是“声音相似，待确认”，不是身份结论，因此不作为实体提及，不参与融合。
CREATE TABLE da_speaker (
  id             VARCHAR(40) PRIMARY KEY,
  org_id         VARCHAR(32) NOT NULL,
  asset_id       VARCHAR(40) NOT NULL REFERENCES da_asset(id),
  task_id        VARCHAR(40) NOT NULL REFERENCES da_machine_task(task_id),
  label          VARCHAR(32) NOT NULL,
  total_ms       BIGINT,
  segment_count  INT         NOT NULL DEFAULT 0,
  candidates     JSONB       NOT NULL DEFAULT '[]',
  superseded_by  VARCHAR(40)
);
CREATE INDEX ix_speaker_asset ON da_speaker (asset_id);

ALTER TABLE da_speaker ENABLE ROW LEVEL SECURITY;
ALTER TABLE da_speaker FORCE ROW LEVEL SECURITY;
CREATE POLICY da_speaker_org_select ON da_speaker FOR SELECT USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true) OR (org_id = 'PUBLIC' AND coalesce(current_setting('app.org_id', true), '') <> ''));
CREATE POLICY da_speaker_org_insert ON da_speaker FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
CREATE POLICY da_speaker_org_update ON da_speaker FOR UPDATE USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true)) WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
CREATE POLICY da_speaker_org_delete ON da_speaker FOR DELETE USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE, DELETE ON da_speaker TO ${app_role};
