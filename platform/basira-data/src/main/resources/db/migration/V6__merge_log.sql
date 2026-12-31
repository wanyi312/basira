-- 实体合并记录（拆分错误合并用，3.7）：合并时记录被合并实体原来的状态、并入保留实体的别名和识别码、
-- 转移的关系（原来的两端和状态）和证据。拆分按记录恢复；合并之后新增到保留实体上的关系和证据留在保留实体。
CREATE TABLE gr_merge_log (
  id                 VARCHAR(40)  PRIMARY KEY,
  org_id             VARCHAR(32)  NOT NULL,
  keep_id            VARCHAR(40)  NOT NULL REFERENCES gr_entity(id),
  merged_id          VARCHAR(40)  NOT NULL REFERENCES gr_entity(id),
  merged_state       VARCHAR(24)  NOT NULL,
  aliases_added      TEXT[]       NOT NULL DEFAULT '{}',
  identifiers_added  JSONB        NOT NULL DEFAULT '{}',
  relations          JSONB        NOT NULL DEFAULT '[]',
  evidence_ids       TEXT[]       NOT NULL DEFAULT '{}',
  reason             VARCHAR(500) NOT NULL,
  merged_by          VARCHAR(64),
  merged_at          TIMESTAMPTZ  NOT NULL,
  split_at           TIMESTAMPTZ,
  split_by           VARCHAR(64)
);
CREATE INDEX ix_merge_log_keep ON gr_merge_log (keep_id) WHERE split_at IS NULL;
CREATE INDEX ix_merge_log_merged ON gr_merge_log (merged_id);

ALTER TABLE gr_merge_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE gr_merge_log FORCE ROW LEVEL SECURITY;
CREATE POLICY gr_merge_log_org_select ON gr_merge_log FOR SELECT
  USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
CREATE POLICY gr_merge_log_org_insert ON gr_merge_log FOR INSERT
  WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
CREATE POLICY gr_merge_log_org_update ON gr_merge_log FOR UPDATE
  USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))
  WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE ON gr_merge_log TO ${app_role};
