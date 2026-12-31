-- 规则试运行（4.2）：规则执行时记录判断用的事实，保留 7 天；试运行用候选规则重放这些事实，统计会产生多少告警。
-- 内容、印证、图谱模式规则的事实按执行的组织记录；航迹事实是公共数据（org_id = PUBLIC，每条航迹每 10 分钟一个样本），
-- 各组织都能用来试运行。
CREATE TABLE biz_rule_fact (
  id           BIGSERIAL    PRIMARY KEY,
  org_id       VARCHAR(32)  NOT NULL,
  rule_type    VARCHAR(24)  NOT NULL,
  subject_key  VARCHAR(80)  NOT NULL,
  facts        JSONB        NOT NULL,
  at           TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_rule_fact_type_at ON biz_rule_fact (rule_type, at);
CREATE INDEX ix_rule_fact_at ON biz_rule_fact (at);

ALTER TABLE biz_rule_fact ENABLE ROW LEVEL SECURITY;
ALTER TABLE biz_rule_fact FORCE ROW LEVEL SECURITY;
CREATE POLICY biz_rule_fact_select ON biz_rule_fact FOR SELECT
  USING (org_id = current_setting('app.org_id', true) OR org_id = 'PUBLIC');
CREATE POLICY biz_rule_fact_insert ON biz_rule_fact FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT ON biz_rule_fact TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE biz_rule_fact_id_seq TO ${app_role};

CREATE FUNCTION biz_rule_fact_purge(before timestamptz) RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE n int;
BEGIN
  DELETE FROM biz_rule_fact WHERE at < before;
  GET DIAGNOSTICS n = ROW_COUNT;
  RETURN n;
END $$;
REVOKE ALL ON FUNCTION biz_rule_fact_purge(timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION biz_rule_fact_purge(timestamptz) TO ${app_role};

-- 图谱模式规则（4.1 graph_pattern）
ALTER TABLE biz_alert_rule DROP CONSTRAINT biz_alert_rule_type_check;
ALTER TABLE biz_alert_rule ADD CONSTRAINT biz_alert_rule_type_check
  CHECK (type IN ('content', 'geofence', 'track_anomaly', 'corroboration', 'graph_pattern'));
