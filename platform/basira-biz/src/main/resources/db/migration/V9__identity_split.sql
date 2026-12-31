-- 阶段 1 第 1-9 项（评审 Z10、Z11）

-- 消歧依据按“实体 + 素材”记录：印证一条关系时只取这条关系的证据所在素材的依据，
-- 不再取实体历史上最强的依据（biz_identity 只作为旧数据的兜底）
CREATE TABLE biz_identity_asset (
  org_id      VARCHAR(32)  NOT NULL,
  entity_id   VARCHAR(40)  NOT NULL,
  asset_id    VARCHAR(40)  NOT NULL,
  basis       VARCHAR(12)  NOT NULL CHECK (basis IN ('identifier', 'name', 'doubt')),
  updated_at  TIMESTAMPTZ  NOT NULL,
  PRIMARY KEY (org_id, entity_id, asset_id)
);
ALTER TABLE biz_identity_asset ENABLE ROW LEVEL SECURITY;
CREATE POLICY biz_identity_asset_org_select ON biz_identity_asset FOR SELECT USING (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_identity_asset_org_insert ON biz_identity_asset FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_identity_asset_org_update ON biz_identity_asset FOR UPDATE USING (org_id = current_setting('app.org_id', true))
  WITH CHECK (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE ON biz_identity_asset TO ${app_role};

-- 组织内拆分错误合并：可信实体的拆分需要审批（与合并对称），审批人必须能阅读实体
INSERT INTO biz_process_template (biz_type, mandatory, enabled, nodes, version, updated_by, updated_at, min_policy) VALUES
  ('entity_split', true, true, '[{"name":"审核员确认","role_code":"REVIEWER","mode":"ANY","timeout_hours":24}]', 1, 'migration:V9', now(),
   '{"required_permissions": ["biz.approval:act", "biz.workbench:read"], "min_nodes": 1}')
ON CONFLICT (biz_type) DO NOTHING;
