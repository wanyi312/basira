-- 阶段 1 第 1-3 项（评审 Z04、Z17）：素材降密需要审批；审批人必须能阅读素材。升密、改语种不需要审批。
INSERT INTO biz_process_template (biz_type, mandatory, enabled, nodes, version, updated_by, updated_at, min_policy) VALUES
  ('asset_declassify', true, true, '[{"name":"审核员审批","role_code":"REVIEWER","mode":"ANY","timeout_hours":24}]', 1, 'migration:V10', now(),
   '{"required_permissions": ["biz.approval:act", "biz.workbench:read"], "min_nodes": 1}')
ON CONFLICT (biz_type) DO NOTHING;
