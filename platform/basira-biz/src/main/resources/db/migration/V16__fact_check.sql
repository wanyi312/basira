-- 事实检测（doc/事实检测设计.md）：按组织保存每次检测的结果（声明、状态、得分、对照材料），工作台显示最近一次。
CREATE TABLE biz_fact_check (
  id          VARCHAR(40)  PRIMARY KEY,
  org_id      VARCHAR(32)  NOT NULL,
  asset_id    VARCHAR(40)  NOT NULL,
  verdict     VARCHAR(12)  NOT NULL CHECK (verdict IN ('high', 'medium', 'low')),
  score       SMALLINT     NOT NULL CHECK (score BETWEEN 0 AND 100),
  result      JSONB        NOT NULL,
  checked_by  VARCHAR(48)  NOT NULL,
  checked_at  TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_fact_check_asset ON biz_fact_check (org_id, asset_id, checked_at DESC);
ALTER TABLE biz_fact_check ENABLE ROW LEVEL SECURITY;
ALTER TABLE biz_fact_check FORCE ROW LEVEL SECURITY;
CREATE POLICY biz_fact_check_select ON biz_fact_check FOR SELECT USING (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_fact_check_insert ON biz_fact_check FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT ON biz_fact_check TO ${app_role};
