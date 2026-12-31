-- 安全管理员从角色模板中去掉的权限点（2026-12-17）。
-- 权限点的预置角色写在各服务代码里，服务每次启动注册时都会按预置补进模板；记录在这里的不再补回，
-- 以安全管理员的维护结果为准。安全管理员重新加入时删除记录。
CREATE TABLE iam_role_template_exclusion (
  template_id      VARCHAR(32)  NOT NULL REFERENCES iam_role_template(id),
  permission_code  VARCHAR(96)  NOT NULL REFERENCES iam_permission(code),
  excluded_by      VARCHAR(32)  NOT NULL,
  excluded_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
  PRIMARY KEY (template_id, permission_code)
);
