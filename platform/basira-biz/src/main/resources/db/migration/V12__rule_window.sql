-- 阶段 1 第 1-12 项（评审 Z54）：所有规则按同一种滑动窗口计数（与试运行相同），状态按组织、规则、主体保存。
-- hits：窗口内最近的命中时间（最多保留“阈值”个）。原航迹规则的固定窗口计数表 biz_track_state 不再使用。
CREATE TABLE biz_rule_window (
  org_id       VARCHAR(32)    NOT NULL,
  rule_id      VARCHAR(40)    NOT NULL,
  subject_key  VARCHAR(120)   NOT NULL,
  hits         TIMESTAMPTZ[]  NOT NULL,
  updated_at   TIMESTAMPTZ    NOT NULL,
  PRIMARY KEY (org_id, rule_id, subject_key)
);
CREATE INDEX ix_rule_window_updated ON biz_rule_window (updated_at);
ALTER TABLE biz_rule_window ENABLE ROW LEVEL SECURITY;
ALTER TABLE biz_rule_window FORCE ROW LEVEL SECURITY;
CREATE POLICY biz_rule_window_select ON biz_rule_window FOR SELECT USING (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_rule_window_insert ON biz_rule_window FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_rule_window_update ON biz_rule_window FOR UPDATE USING (org_id = current_setting('app.org_id', true))
  WITH CHECK (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE ON biz_rule_window TO ${app_role};

-- 每日清理一并删除超过 2 天未更新的窗口（窗口最长 1440 分钟）
CREATE OR REPLACE FUNCTION biz_rule_fact_purge(before timestamptz) RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE n int;
BEGIN
  DELETE FROM biz_rule_fact WHERE at < before;
  GET DIAGNOSTICS n = ROW_COUNT;
  DELETE FROM biz_rule_window WHERE updated_at < now() - interval '2 days';
  DELETE FROM biz_track_state WHERE updated_at < now() - interval '2 days';
  RETURN n;
END $$;
