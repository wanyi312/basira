-- 保留组织与内置角色。三员的初始账号由安装命令创建（BootstrapService），不写在迁移脚本中。
INSERT INTO iam_org (id, type, name, status, created_by) VALUES
  ('PLATFORM', 'PLATFORM', '平台', 'ACTIVE', 'install'),
  ('PUBLIC',   'PUBLIC',   '公共数据', 'ACTIVE', 'install');

INSERT INTO iam_role (id, org_id, code, name, kind, status) VALUES
  ('ROLE-SYS_ADMIN',   'PLATFORM', 'SYS_ADMIN',   '系统管理员', 'BUILTIN', 'ACTIVE'),
  ('ROLE-SEC_ADMIN',   'PLATFORM', 'SEC_ADMIN',   '安全管理员', 'BUILTIN', 'ACTIVE'),
  ('ROLE-SEC_AUDITOR', 'PLATFORM', 'SEC_AUDITOR', '安全审计员', 'BUILTIN', 'ACTIVE');

INSERT INTO iam_role_template (id, code, name) VALUES
  ('TPL-ORG_ADMIN', 'ORG_ADMIN', '组织管理员'),
  ('TPL-REVIEWER',  'REVIEWER',  '审核员'),
  ('TPL-MEMBER',    'MEMBER',    '普通成员');

INSERT INTO iam_security_policy (key, value, updated_by) VALUES
  ('password', '{"min_length":10,"min_classes":3,"max_age_days":90,"history":5}', 'install'),
  ('lockout',  '{"max_failures":5,"lock_minutes":15}', 'install'),
  ('session',  '{"idle_minutes":30,"absolute_hours":8,"admin_max_sessions":1,"user_max_sessions":3}', 'install');
