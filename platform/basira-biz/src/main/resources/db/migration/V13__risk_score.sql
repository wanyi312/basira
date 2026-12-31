-- 风险分制（doc/风险分制设计.md）：内容规则的风险权重累加成素材的风险分，按组织保存；分数为 0 时不保存。
-- rules：构成（规则、版本、名称、权重、级别、各条件是否满足）。
CREATE TABLE biz_risk_score (
  org_id        VARCHAR(32)   NOT NULL,
  subject_key   VARCHAR(80)   NOT NULL,
  asset_id      VARCHAR(40)   NOT NULL,
  title         TEXT,
  source_type   VARCHAR(32),
  captured_at   TIMESTAMPTZ,
  score         SMALLINT      NOT NULL CHECK (score BETWEEN 1 AND 100),
  level         VARCHAR(12)   NOT NULL CHECK (level IN ('low', 'medium', 'high', 'critical')),
  rules         JSONB         NOT NULL,
  evaluated_at  TIMESTAMPTZ   NOT NULL,
  PRIMARY KEY (org_id, subject_key)
);
CREATE INDEX ix_risk_score_asset ON biz_risk_score (org_id, asset_id);
CREATE INDEX ix_risk_score_list ON biz_risk_score (org_id, source_type, captured_at DESC);
ALTER TABLE biz_risk_score ENABLE ROW LEVEL SECURITY;
ALTER TABLE biz_risk_score FORCE ROW LEVEL SECURITY;
CREATE POLICY biz_risk_score_select ON biz_risk_score FOR SELECT USING (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_risk_score_insert ON biz_risk_score FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_risk_score_update ON biz_risk_score FOR UPDATE USING (org_id = current_setting('app.org_id', true))
  WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_risk_score_delete ON biz_risk_score FOR DELETE USING (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE, DELETE ON biz_risk_score TO ${app_role};

-- 有带权重的已发布内容规则的组织：公共素材在这些组织打分（不受关注范围限制）
CREATE FUNCTION biz_risk_orgs() RETURNS TABLE (org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT DISTINCT org_id FROM biz_alert_rule
  WHERE status = 'PUBLISHED' AND type = 'content' AND coalesce((definition->>'risk_weight')::int, 0) > 0
$$;
REVOKE ALL ON FUNCTION biz_risk_orgs() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION biz_risk_orgs() TO ${app_role};
