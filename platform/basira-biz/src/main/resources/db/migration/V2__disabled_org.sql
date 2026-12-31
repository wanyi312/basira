-- 已停用的组织（账号权限服务的 iam.org.disabled）。平台级记录，不按组织隔离：融合、规则分发需要跨组织判断
CREATE TABLE biz_disabled_org (
  org_id       VARCHAR(32) PRIMARY KEY,
  disabled_at  TIMESTAMPTZ NOT NULL
);
GRANT SELECT, INSERT ON biz_disabled_org TO ${app_role};
