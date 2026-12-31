-- 评审 Z29：签发时的分发范围随报告保存，本组织内阅读已签发报告受分发范围控制（为空 = 本组织全体，签发早于本迁移的报告）
ALTER TABLE biz_report ADD COLUMN recipients JSONB;

-- 评审 Z58：规则执行失败（异常、正则超时）留记录，可以在管理台重试
CREATE TABLE biz_rule_failure (
  id           VARCHAR(40)  PRIMARY KEY,
  org_id       VARCHAR(32)  NOT NULL,
  rule_id      VARCHAR(40)  NOT NULL,
  rule_name    VARCHAR(200),
  rule_type    VARCHAR(32)  NOT NULL,
  kind         VARCHAR(16)  NOT NULL,          -- ERROR 异常 / TIMEOUT 正则超时（按未命中处理）
  subject_key  VARCHAR(200) NOT NULL,
  error        VARCHAR(500),
  input        JSONB        NOT NULL,          -- 重试所需：facts、subject、subject_name、evidence、at
  status       VARCHAR(16)  NOT NULL DEFAULT 'NEW',   -- NEW / RETRIED / IGNORED
  attempts     INT          NOT NULL DEFAULT 0,
  created_at   TIMESTAMPTZ  NOT NULL,
  resolved_at  TIMESTAMPTZ,
  resolved_by  VARCHAR(48)
);
CREATE INDEX biz_rule_failure_new ON biz_rule_failure (org_id, status, created_at DESC);
ALTER TABLE biz_rule_failure ENABLE ROW LEVEL SECURITY;
ALTER TABLE biz_rule_failure FORCE ROW LEVEL SECURITY;
CREATE POLICY biz_rule_failure_org_select ON biz_rule_failure FOR SELECT USING (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_rule_failure_org_insert ON biz_rule_failure FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_rule_failure_org_update ON biz_rule_failure FOR UPDATE USING (org_id = current_setting('app.org_id', true))
  WITH CHECK (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE ON biz_rule_failure TO ${app_role};

-- 评审 Z31：可信对象降级（可信 → 候选）必须经审核员审批，与提升对称
INSERT INTO biz_process_template (biz_type, mandatory, enabled, nodes, version, updated_by, updated_at, min_policy) VALUES
  ('trust_demote', true, true, '[{"name":"审核员确认","role_code":"REVIEWER","mode":"ANY","timeout_hours":24}]', 1, 'migration:V21', now(),
   '{"required_permissions": ["biz.approval:act", "biz.workbench:read"], "min_nodes": 1}')
ON CONFLICT (biz_type) DO NOTHING;
