-- 证据池（文档情报中心、音频分析台）：分析员从素材原文或转写中摘出的片段，供研判结论和报告引用。
CREATE TABLE biz_excerpt (
  id          VARCHAR(40)  PRIMARY KEY,
  org_id      VARCHAR(32)  NOT NULL,
  asset_id    VARCHAR(40)  NOT NULL,
  segment_id  VARCHAR(40),
  start_ms    BIGINT,
  end_ms      BIGINT,
  text        TEXT         NOT NULL,
  note        TEXT,
  created_by  VARCHAR(48)  NOT NULL,
  created_at  TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_excerpt_asset ON biz_excerpt (org_id, asset_id, created_at);

ALTER TABLE biz_excerpt ENABLE ROW LEVEL SECURITY;
CREATE POLICY biz_excerpt_org_select ON biz_excerpt FOR SELECT USING (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_excerpt_org_insert ON biz_excerpt FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_excerpt_org_delete ON biz_excerpt FOR DELETE USING (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, DELETE ON biz_excerpt TO ${app_role};
