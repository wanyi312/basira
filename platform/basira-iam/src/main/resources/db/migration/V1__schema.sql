-- V1：公共 SDK 表 + 账号权限服务表。表结构见《账号权限服务与公共SDK详细设计》1.6。
-- 账号权限表不按组织开启行级安全：平台管理员需要跨组织管理，范围检查在服务层显式进行（OrgScopeGuard）。

-- 公共 SDK 使用的表。各服务把本文件内容复制到自己的第一个 Flyway 迁移脚本中。
-- 这些表不按组织隔离（不开启行级安全）：组织信息在事件的 headers 中，由消费方恢复上下文。

CREATE TABLE sdk_outbox (
  id               BIGSERIAL    PRIMARY KEY,
  event_id         VARCHAR(40)  NOT NULL UNIQUE,
  topic            VARCHAR(128) NOT NULL,
  msg_key          VARCHAR(128),
  headers          JSONB        NOT NULL,
  payload          JSONB        NOT NULL,
  status           VARCHAR(16)  NOT NULL,          -- PENDING | SENT | FAILED
  attempts         INT          NOT NULL DEFAULT 0,
  last_error       TEXT,
  next_attempt_at  TIMESTAMPTZ  NOT NULL,
  created_at       TIMESTAMPTZ  NOT NULL,
  sent_at          TIMESTAMPTZ
);
CREATE INDEX ix_outbox_pending ON sdk_outbox (next_attempt_at) WHERE status = 'PENDING';

CREATE TABLE sdk_consumed_event (
  event_id     VARCHAR(40) NOT NULL,
  consumer     VARCHAR(96) NOT NULL,
  consumed_at  TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (event_id, consumer)
);

-- 组织
CREATE TABLE iam_org (
  id          VARCHAR(32)  PRIMARY KEY,
  type        VARCHAR(16)  NOT NULL CHECK (type IN ('PLATFORM', 'PUBLIC', 'TENANT')),
  name        VARCHAR(128) NOT NULL,
  status      VARCHAR(16)  NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED', 'ARCHIVED')),
  created_by  VARCHAR(32)  NOT NULL,
  created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
  updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
  version     INT          NOT NULL DEFAULT 1
);
CREATE UNIQUE INDEX uk_org_name ON iam_org (name) WHERE type = 'TENANT';

-- 账号（登录名为工号，全平台唯一）
CREATE TABLE iam_account (
  id                    VARCHAR(32)  PRIMARY KEY,
  org_id                VARCHAR(32)  NOT NULL REFERENCES iam_org(id),
  employee_no           VARCHAR(32)  NOT NULL UNIQUE,
  display_name          VARCHAR(64)  NOT NULL,
  phone_enc             BYTEA,
  email_enc             BYTEA,
  account_type          VARCHAR(16)  NOT NULL CHECK (account_type IN ('PLATFORM', 'ORG')),
  status                VARCHAR(24)  NOT NULL CHECK (status IN ('ACTIVE', 'LOCKED', 'DISABLED')),
  password_hash         VARCHAR(255) NOT NULL,
  password_changed_at   TIMESTAMPTZ  NOT NULL,
  must_change_password  BOOLEAN      NOT NULL DEFAULT TRUE,
  failed_attempts       INT          NOT NULL DEFAULT 0,
  locked_until          TIMESTAMPTZ,
  mfa_required          BOOLEAN      NOT NULL DEFAULT FALSE,
  authz_version         INT          NOT NULL DEFAULT 1,
  last_login_at         TIMESTAMPTZ,
  last_login_ip         VARCHAR(64),
  created_by            VARCHAR(32)  NOT NULL,
  created_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
  updated_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
  version               INT          NOT NULL DEFAULT 1,
  UNIQUE (id, org_id),
  CHECK ((account_type = 'PLATFORM') = (org_id = 'PLATFORM')),
  CHECK (org_id <> 'PUBLIC')
);

-- 权限点目录（各服务启动时注册）
CREATE TABLE iam_permission (
  code           VARCHAR(96)  PRIMARY KEY,
  service        VARCHAR(48)  NOT NULL,
  name           VARCHAR(128) NOT NULL,
  scope          VARCHAR(16)  NOT NULL CHECK (scope IN ('PLATFORM', 'ORG')),
  org_grantable  BOOLEAN      NOT NULL,
  sensitive      BOOLEAN      NOT NULL,
  deprecated     BOOLEAN      NOT NULL DEFAULT FALSE,
  CHECK (NOT (scope = 'PLATFORM' AND org_grantable))
);

-- 角色模板（安全管理员维护，开通组织时据此生成预置角色）
CREATE TABLE iam_role_template (
  id          VARCHAR(32)  PRIMARY KEY,
  code        VARCHAR(48)  NOT NULL UNIQUE,
  name        VARCHAR(64)  NOT NULL,
  version     INT          NOT NULL DEFAULT 1
);
CREATE TABLE iam_role_template_permission (
  template_id      VARCHAR(32) NOT NULL REFERENCES iam_role_template(id),
  permission_code  VARCHAR(96) NOT NULL REFERENCES iam_permission(code),
  PRIMARY KEY (template_id, permission_code)
);

-- 角色
CREATE TABLE iam_role (
  id           VARCHAR(96)  PRIMARY KEY,                -- 平台角色 ROLE-<编码>；组织角色 <组织ID>:<编码>，与审批候选组一致
  org_id       VARCHAR(32)  NOT NULL REFERENCES iam_org(id),
  code         VARCHAR(48)  NOT NULL,
  name         VARCHAR(64)  NOT NULL,
  kind         VARCHAR(16)  NOT NULL CHECK (kind IN ('BUILTIN', 'PRESET', 'CUSTOM')),
  template_id  VARCHAR(32)  REFERENCES iam_role_template(id),
  status       VARCHAR(16)  NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED')),
  version      INT          NOT NULL DEFAULT 1,
  UNIQUE (org_id, code),
  UNIQUE (id, org_id)
);
CREATE TABLE iam_role_permission (
  role_id          VARCHAR(96) NOT NULL REFERENCES iam_role(id),
  permission_code  VARCHAR(96) NOT NULL REFERENCES iam_permission(code),
  PRIMARY KEY (role_id, permission_code)
);

-- 账号-角色：复合外键保证账号与角色属于同一组织（SoD-1），不能给自己授权（SoD-3）
CREATE TABLE iam_account_role (
  account_id  VARCHAR(32) NOT NULL,
  role_id     VARCHAR(96) NOT NULL,
  org_id      VARCHAR(32) NOT NULL,
  granted_by  VARCHAR(32) NOT NULL,
  granted_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (account_id, role_id),
  FOREIGN KEY (account_id, org_id) REFERENCES iam_account(id, org_id),
  FOREIGN KEY (role_id, org_id)    REFERENCES iam_role(id, org_id),
  CHECK (granted_by <> account_id)
);
-- SoD-2：一个平台账号只能持有一种三员角色
CREATE UNIQUE INDEX uk_one_platform_role ON iam_account_role (account_id) WHERE org_id = 'PLATFORM';

-- 双因素（TOTP）
CREATE TABLE iam_mfa_credential (
  id          VARCHAR(32) PRIMARY KEY,
  account_id  VARCHAR(32) NOT NULL REFERENCES iam_account(id),
  type        VARCHAR(16) NOT NULL CHECK (type IN ('TOTP')),
  secret_enc  BYTEA       NOT NULL,
  status      VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'ACTIVE', 'REVOKED')),
  last_used_step BIGINT,                         -- 防重放：已使用过的最大时间步
  bound_at    TIMESTAMPTZ
);
CREATE UNIQUE INDEX uk_mfa_active ON iam_mfa_credential (account_id) WHERE status = 'ACTIVE';

CREATE TABLE iam_mfa_recovery_code (
  account_id  VARCHAR(32)  NOT NULL REFERENCES iam_account(id),
  code_hash   VARCHAR(255) NOT NULL,
  used_at     TIMESTAMPTZ
);

-- 历史密码（禁止复用最近 N 次）
CREATE TABLE iam_password_history (
  account_id     VARCHAR(32)  NOT NULL REFERENCES iam_account(id),
  password_hash  VARCHAR(255) NOT NULL,
  created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- 会话
CREATE TABLE iam_session (
  id                  VARCHAR(40)  PRIMARY KEY,
  account_id          VARCHAR(32)  NOT NULL REFERENCES iam_account(id),
  refresh_token_hash  CHAR(64)     NOT NULL UNIQUE,
  prev_refresh_hash   CHAR(64),                       -- 上一个 refresh token 的哈希：再次出现说明被盗用，立即注销会话
  client_ip           VARCHAR(64),
  user_agent          VARCHAR(256),
  delegation_id       VARCHAR(32),
  created_at          TIMESTAMPTZ  NOT NULL,
  last_active_at      TIMESTAMPTZ  NOT NULL,
  expires_at          TIMESTAMPTZ  NOT NULL,
  revoked_at          TIMESTAMPTZ,
  revoked_reason      VARCHAR(64)
);
CREATE INDEX ix_session_account ON iam_session (account_id) WHERE revoked_at IS NULL;

-- 安全策略
CREATE TABLE iam_security_policy (
  key         VARCHAR(64) PRIMARY KEY,
  value       JSONB       NOT NULL,
  updated_by  VARCHAR(32) NOT NULL,
  updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  version     INT         NOT NULL DEFAULT 1
);

-- 代管访问
CREATE TABLE iam_delegated_access (
  id                    VARCHAR(32) PRIMARY KEY,
  requester_id          VARCHAR(32) NOT NULL REFERENCES iam_account(id),
  target_org_id         VARCHAR(32) NOT NULL REFERENCES iam_org(id),
  reason                TEXT        NOT NULL,
  scope                 JSONB       NOT NULL,
  read_only             BOOLEAN     NOT NULL DEFAULT TRUE,
  duration_minutes      INT         NOT NULL CHECK (duration_minutes BETWEEN 15 AND 480),
  status                VARCHAR(24) NOT NULL,
  security_reviewer_id  VARCHAR(32),
  security_reviewed_at  TIMESTAMPTZ,
  org_approver_id       VARCHAR(32),
  org_approved_at       TIMESTAMPTZ,
  starts_at             TIMESTAMPTZ,
  expires_at            TIMESTAMPTZ,
  ended_by              VARCHAR(32),
  ended_at              TIMESTAMPTZ,
  created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
  version               INT         NOT NULL DEFAULT 1,
  CHECK (target_org_id NOT IN ('PLATFORM', 'PUBLIC')),
  CHECK (security_reviewer_id IS NULL OR security_reviewer_id <> requester_id),
  CHECK (org_approver_id IS NULL OR org_approver_id <> requester_id)
);

-- 权限快照版本（角色权限或模板变化时 +1，SDK 据此增量拉取）
CREATE TABLE iam_snapshot_version (
  id       SMALLINT PRIMARY KEY CHECK (id = 1),
  version  BIGINT   NOT NULL
);
INSERT INTO iam_snapshot_version VALUES (1, 1);

-- 登录过程中的一次性票据（双因素校验、首次改密、绑定双因素），只存哈希
CREATE TABLE iam_login_ticket (
  token_hash  CHAR(64)    PRIMARY KEY,
  account_id  VARCHAR(32) NOT NULL REFERENCES iam_account(id),
  purpose     VARCHAR(24) NOT NULL CHECK (purpose IN ('MFA_VERIFY', 'PASSWORD_CHANGE', 'MFA_ENROLL')),
  expires_at  TIMESTAMPTZ NOT NULL,
  used_at     TIMESTAMPTZ
);

-- 服务客户端（服务令牌，client_credentials）
CREATE TABLE iam_service_client (
  id           VARCHAR(48)  PRIMARY KEY,            -- 服务名，即服务令牌的 sub
  secret_hash  VARCHAR(255) NOT NULL,
  permissions  TEXT[]       NOT NULL DEFAULT '{}',  -- 服务身份的权限点，如 data.public:write
  status       VARCHAR(16)  NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED')),
  created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);
