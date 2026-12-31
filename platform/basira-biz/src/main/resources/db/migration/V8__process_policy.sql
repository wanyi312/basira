-- 审批流程的最低要求（评审 Z28、阶段 1 第 1-7 项）
--   required_permissions：节点角色必须持有的权限点。内容审批（报告、研判、关系、合并、告警处置）的审批人必须能审批、能阅读审批对象；
--   规则、本体发布只要求能审批。组织只能加严（换成持有这些权限的角色、增加节点），不能放宽。
--   min_nodes：至少几个审批节点（必须审批的业务至少 1 个）。
ALTER TABLE biz_process_template ADD COLUMN min_policy JSONB NOT NULL DEFAULT '{"required_permissions": ["biz.approval:act"], "min_nodes": 1}';
UPDATE biz_process_template SET min_policy = '{"required_permissions": ["biz.approval:act", "biz.workbench:read"], "min_nodes": 1}'
 WHERE biz_type IN ('report_publish', 'report_cross_org', 'assessment_verify', 'relation_verify', 'entity_merge', 'alert_close', 'alert_escalate');

-- 跨组织交付：审批人必须能阅读报告（评审 R3-P10），默认节点从组织管理员改为审核员（只在模板仍是原默认值时修改）
UPDATE biz_process_template
   SET nodes = '[{"mode": "ANY", "name": "审核员审批", "role_code": "REVIEWER", "timeout_hours": 24}]', version = version + 1,
       updated_by = 'migration:V8', updated_at = now()
 WHERE biz_type = 'report_cross_org' AND nodes = '[{"mode": "ANY", "name": "组织管理员审批", "role_code": "ORG_ADMIN", "timeout_hours": 24}]';

-- 流程变更的原因（界面要求填写，之前没有保存）
ALTER TABLE biz_process_def ADD COLUMN reason TEXT;

-- 没有合格审批人时转给组织管理员（兜底）要记录在审批记录中（第 7 节决策 3 的过渡方案）
ALTER TABLE biz_approval_action DROP CONSTRAINT IF EXISTS biz_approval_action_action_check;
ALTER TABLE biz_approval_action ADD CONSTRAINT biz_approval_action_action_check
  CHECK (action IN ('SUBMIT', 'APPROVE', 'REJECT', 'TRANSFER', 'WITHDRAW', 'FALLBACK'));
