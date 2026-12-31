# 账号权限服务与公共 SDK 详细设计

2026-12-12 · 依据《Basira微服务架构设计方案》

## 0. 范围与依据

本文档细化两部分：

- **账号权限服务**：组织、账号、角色、权限点、认证、三员分立、代管访问。
- **公共 SDK**：所有后端服务共用的上下文、鉴权、组织数据隔离、事件、审计、异步任务、错误码。

两者是其他所有服务的前置依赖，必须最先定型。

设计依据（架构方案中已确认的决定）：

| 决定 | 本文影响 |
| --- | --- |
| 按等保三级建设，平台层三员分立 | 平台角色、职责分离规则、双因素登录、登录策略 |
| 组织是最高层级，不设部门 | 账号只属于一个组织；审批人按“组织 + 角色”查询 |
| 组织成员可见本组织全部数据，公共数据归 `PUBLIC` | SDK 的组织数据拦截规则 |
| 平台人员默认看不到组织业务数据，需要时走代管访问 | 代管访问的状态机和临时令牌 |
| 审计日志在线保留 12 个月 | 审计事件结构 |
| 暂不做密评，不用国密 | 使用 RS256、bcrypt、AES-GCM；算法实现集中封装，以后可替换 |
| 不做网络隔离 | **下游服务不能只信任网关转发的请求头，必须自己校验令牌**（见 2.3） |

### 对架构方案的两处修订

1. **代管访问的审批不走 Flowable**，改为账号权限服务内置的两步状态机。原因：业务服务本身依赖账号权限服务查询审批人，如果账号权限服务反过来依赖业务服务的审批模块，会形成循环依赖。代管访问的流程是固定的两步（安全管理员审核 → 组织管理员同意），不需要可配置。待办仍通过事件交给通知交付服务。
2. **网关校验令牌后原样转发令牌，下游服务用 SDK 再次校验**，而不是网关解析后用明文请求头传用户信息。原因：系统不做网络隔离，明文请求头可以被伪造。

---

## 1. 账号权限服务

### 1.1 职责边界

| 负责 | 不负责 |
| --- | --- |
| 组织的开通、停用、归档 | 组织的业务数据 |
| 账号生命周期、密码、双因素凭证 | 用户的业务偏好设置 |
| 权限点目录、角色模板、角色、授权 | 审批流程本身（业务服务负责） |
| 登录、令牌签发与吊销、会话管理 | 审计日志的存储与检索（审计服务负责） |
| 三员职责分离规则 | 消息推送（通知交付服务负责） |
| 代管访问的申请、审核、授权、临时令牌 | |
| 为其他服务提供审批人员查询、权限快照、公钥（JWKS） | |

### 1.2 组织类型

系统中有三类组织，前两类在安装时创建，不能删除：

| 组织 ID | 类型 | 用途 | 能否登录 |
| --- | --- | --- | --- |
| `PLATFORM` | PLATFORM | 三员账号的归属 | 能（仅三员账号） |
| `PUBLIC` | PUBLIC | 公共信源数据和公共图谱的归属 | 能（仅公共数据管理员账号，2026-12-15 新增） |
| `ORG-xxxxxx` | TENANT | 业务组织 | 能 |

### 1.3 角色体系

| 角色 | 编码 | 所属组织 | 种类 | 谁能授予 |
| --- | --- | --- | --- | --- |
| 系统管理员 | `SYS_ADMIN` | PLATFORM | 内置，不可修改 | 安全管理员 |
| 安全管理员 | `SEC_ADMIN` | PLATFORM | 内置，不可修改 | 安全管理员（不能授予自己） |
| 安全审计员 | `SEC_AUDITOR` | PLATFORM | 内置，不可修改 | 安全管理员 |
| 组织管理员 | `ORG_ADMIN` | 各业务组织 | 预置（由模板生成） | 安全管理员 |
| 审核员 | `REVIEWER` | 各业务组织 | 预置（由模板生成） | 本组织的组织管理员 |
| 普通成员 | `MEMBER` | 各业务组织 | 预置（由模板生成） | 本组织的组织管理员 |
| 公共数据管理员 | `PUBLIC_CURATOR` | PUBLIC | 内置，不可修改 | 安全管理员 |
| 自定义角色 | 组织自定 | 各业务组织 | 自定义 | 本组织的组织管理员 |

- **角色模板**由安全管理员维护。开通新组织时，按模板在该组织内生成预置角色。模板修改后，同步到各组织的预置角色，但不影响自定义角色。
- **自定义角色**由组织管理员在本组织内创建，只能从“对组织开放”的权限点中选择（见 1.4）。
- **公共数据管理员**维护本体、修正公共图谱（见《业务服务详细设计》8.1、8.2）。账号归 PUBLIC 组织，由系统管理员创建、安全管理员授予角色，强制双因素。因为账号的组织是 PUBLIC，组织隔离规则自然保证它只能看到公共数据，看不到任何业务组织的数据。PUBLIC 组织不能创建其他角色，也没有组织管理员。

### 1.4 权限点

**命名规则**：`<域>.<资源>:<操作>`，全部小写。例如 `biz.approval:act`、`iam.account:create`。

**权限点属性：**

| 属性 | 含义 |
| --- | --- |
| `scope` | `PLATFORM`（只能给平台角色）或 `ORG`（只能给组织角色） |
| `org_grantable` | 组织管理员能否把它放进自定义角色。组织管理类权限（如 `iam.org-account:create`）为否，只属于 ORG_ADMIN |
| `sensitive` | 敏感操作，例如导出、删除、授权。会强制记录审计（走 outbox） |

**权限点由各服务在代码里声明**。服务启动时向账号权限服务注册；同时 SDK 在启动时检查：代码中 `@RequirePermission` 用到的权限码都已声明，否则启动失败。这样拼错的权限码在启动时就能发现，不会在运行时被悄悄放行。

**目录示例（节选）：**

| 权限点 | scope | 对组织开放 | 敏感 | 预置给 |
| --- | --- | --- | --- | --- |
| `iam.org:create` / `iam.org:disable` | PLATFORM | — | 是 | SYS_ADMIN |
| `iam.account:create` / `iam.account:disable` | PLATFORM | — | 是 | SYS_ADMIN |
| `iam.role:grant-platform` | PLATFORM | — | 是 | SEC_ADMIN |
| `iam.role-template:manage` | PLATFORM | — | 是 | SEC_ADMIN |
| `iam.policy:manage` | PLATFORM | — | 是 | SEC_ADMIN |
| `iam.delegation:request` | PLATFORM | — | 是 | SYS_ADMIN |
| `iam.delegation:review` | PLATFORM | — | 是 | SEC_ADMIN |
| `audit.log:read-platform` / `audit.log:export` | PLATFORM | — | 是 | SEC_AUDITOR |
| `audit.log:read-auditor` | PLATFORM | — | 是 | SEC_ADMIN（只能查看安全审计员的操作） |
| `iam.org-account:create` / `iam.org-account:disable` | ORG | 否 | 是 | ORG_ADMIN |
| `iam.org-role:manage` / `iam.org-role:grant` | ORG | 否 | 是 | ORG_ADMIN |
| `iam.delegation:approve` | ORG | 否 | 是 | ORG_ADMIN |
| `audit.log:read-org` | ORG | 否 | 否 | ORG_ADMIN |
| `source.asset:upload` | ORG | 是 | 否 | REVIEWER、MEMBER |
| `biz.workbench:read` | ORG | 是 | 否 | REVIEWER、MEMBER |
| `biz.report:submit` | ORG | 是 | 否 | REVIEWER、MEMBER |
| `biz.approval:act` | ORG | 是 | 否 | REVIEWER |
| `biz.report:export` | ORG | 是 | 是 | 无（按需授予） |

> 完整的业务权限点见各服务详细设计的“权限点”章节，此处只列举示例。

### 1.5 职责分离规则

以下规则由账号权限服务强制执行，违反时直接拒绝，并记录审计：

| 编号 | 规则 | 实现方式 |
| --- | --- | --- |
| SoD-1 | 账号只能持有**本组织**的角色。三员账号只能有平台角色，业务账号只能有本组织角色 | 数据库复合外键：`(account_id, org_id)` 和 `(role_id, org_id)` 同时约束（见 1.6） |
| SoD-2 | 一个平台账号只能持有一种三员角色 | 应用层校验 + 部分唯一索引 |
| SoD-3 | 不能给自己授权或撤权 | 应用层校验 `operator_id ≠ account_id` |
| SoD-4 | 平台角色和 ORG_ADMIN 只能由安全管理员授予；其他组织角色只能由本组织的组织管理员授予 | 授权接口按权限点分开 |
| SoD-5 | 每种三员角色至少保留 1 个可用账号；每个组织至少保留 1 名组织管理员，少于 2 名时在管理台提示 | 停用和撤权前检查 |
| SoD-6 | 自定义角色的权限只能从 `scope=ORG` 且 `org_grantable=true` 的权限点中选 | 保存角色时校验 |
| SoD-7 | 系统管理员可以创建账号，但不能授权；安全管理员可以授权，但不能创建账号 | 权限点分配（`iam.account:create` 与 `iam.role:grant-platform` 不在同一角色中） |
| SoD-8 | PUBLIC 组织的账号只能持有 `PUBLIC_CURATOR`；三员不能兼任公共数据管理员 | SoD-1 的复合外键 + PUBLIC 组织只有这一个角色 |

> “审批人不能审批自己提交的事项”由业务服务在选择候选人时执行，不在本服务内。

### 1.6 数据模型（PostgreSQL）

所有表带 `created_at`、`updated_at`；需要乐观锁的表带 `version`。以下只列核心字段。

```sql
-- 组织
CREATE TABLE iam_org (
  id          VARCHAR(32)  PRIMARY KEY,           -- PLATFORM / PUBLIC / ORG-xxxxxx
  type        VARCHAR(16)  NOT NULL,              -- PLATFORM | PUBLIC | TENANT
  name        VARCHAR(128) NOT NULL,
  status      VARCHAR(16)  NOT NULL,              -- ACTIVE | DISABLED | ARCHIVED
  created_by  VARCHAR(32)  NOT NULL,
  version     INT          NOT NULL DEFAULT 1
);
CREATE UNIQUE INDEX uk_org_name ON iam_org(name) WHERE type = 'TENANT';

-- 账号
CREATE TABLE iam_account (
  id                    VARCHAR(32)  PRIMARY KEY,
  org_id                VARCHAR(32)  NOT NULL REFERENCES iam_org(id),
  employee_no           VARCHAR(32)  NOT NULL UNIQUE,   -- 工号，即登录名，全平台唯一
  display_name          VARCHAR(64)  NOT NULL,
  phone_enc             BYTEA,                    -- AES-GCM 加密
  email_enc             BYTEA,
  account_type          VARCHAR(16)  NOT NULL,    -- PLATFORM | ORG | SERVICE
  status                VARCHAR(24)  NOT NULL,    -- PENDING_ACTIVATION | ACTIVE | LOCKED | DISABLED
  password_hash         VARCHAR(255),             -- bcrypt
  password_changed_at   TIMESTAMPTZ,
  must_change_password  BOOLEAN      NOT NULL DEFAULT TRUE,
  failed_attempts       INT          NOT NULL DEFAULT 0,
  locked_until          TIMESTAMPTZ,
  mfa_required          BOOLEAN      NOT NULL DEFAULT FALSE,
  authz_version         INT          NOT NULL DEFAULT 1,   -- 角色变化时 +1，用于让旧令牌失效
  last_login_at         TIMESTAMPTZ,
  last_login_ip         INET,
  version               INT          NOT NULL DEFAULT 1,
  UNIQUE (id, org_id),
  CHECK ((account_type = 'PLATFORM') = (org_id = 'PLATFORM'))
);

-- 权限点目录
CREATE TABLE iam_permission (
  code           VARCHAR(96)  PRIMARY KEY,         -- biz.approval:act
  service        VARCHAR(48)  NOT NULL,            -- 声明它的服务
  name           VARCHAR(128) NOT NULL,
  scope          VARCHAR(16)  NOT NULL,            -- PLATFORM | ORG
  org_grantable  BOOLEAN      NOT NULL,
  sensitive      BOOLEAN      NOT NULL,
  deprecated     BOOLEAN      NOT NULL DEFAULT FALSE
);

-- 角色模板（安全管理员维护）
CREATE TABLE iam_role_template (
  id          VARCHAR(32)  PRIMARY KEY,
  code        VARCHAR(48)  NOT NULL UNIQUE,         -- ORG_ADMIN / REVIEWER / MEMBER
  name        VARCHAR(64)  NOT NULL,
  version     INT          NOT NULL DEFAULT 1
);
CREATE TABLE iam_role_template_permission (
  template_id      VARCHAR(32) REFERENCES iam_role_template(id),
  permission_code  VARCHAR(96) REFERENCES iam_permission(code),
  PRIMARY KEY (template_id, permission_code)
);

-- 角色（平台内置角色、各组织的预置角色和自定义角色）
CREATE TABLE iam_role (
  id           VARCHAR(32)  PRIMARY KEY,
  org_id       VARCHAR(32)  NOT NULL REFERENCES iam_org(id),
  code         VARCHAR(48)  NOT NULL,
  name         VARCHAR(64)  NOT NULL,
  kind         VARCHAR(16)  NOT NULL,              -- BUILTIN | PRESET | CUSTOM
  template_id  VARCHAR(32)  REFERENCES iam_role_template(id),
  status       VARCHAR(16)  NOT NULL,              -- ACTIVE | DISABLED
  version      INT          NOT NULL DEFAULT 1,
  UNIQUE (org_id, code),
  UNIQUE (id, org_id)
);
CREATE TABLE iam_role_permission (
  role_id          VARCHAR(32) REFERENCES iam_role(id),
  permission_code  VARCHAR(96) REFERENCES iam_permission(code),
  PRIMARY KEY (role_id, permission_code)
);

-- 账号-角色：复合外键保证账号与角色属于同一组织（SoD-1）
CREATE TABLE iam_account_role (
  account_id  VARCHAR(32) NOT NULL,
  role_id     VARCHAR(32) NOT NULL,
  org_id      VARCHAR(32) NOT NULL,
  granted_by  VARCHAR(32) NOT NULL,
  granted_at  TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (account_id, role_id),
  FOREIGN KEY (account_id, org_id) REFERENCES iam_account(id, org_id),
  FOREIGN KEY (role_id, org_id)    REFERENCES iam_role(id, org_id),
  CHECK (granted_by <> account_id)                                  -- SoD-3
);

-- 双因素凭证
CREATE TABLE iam_mfa_credential (
  id          VARCHAR(32) PRIMARY KEY,
  account_id  VARCHAR(32) NOT NULL REFERENCES iam_account(id),
  type        VARCHAR(16) NOT NULL,                -- 当前只有 TOTP，保留字段便于以后扩展
  secret_enc  BYTEA,                              -- TOTP 种子，AES-GCM 加密
  status      VARCHAR(16) NOT NULL,                -- ACTIVE | REVOKED
  bound_at    TIMESTAMPTZ NOT NULL
);

-- 历史密码（禁止复用最近 N 次）
CREATE TABLE iam_password_history (
  account_id     VARCHAR(32) NOT NULL REFERENCES iam_account(id),
  password_hash  VARCHAR(255) NOT NULL,
  created_at     TIMESTAMPTZ NOT NULL
);

-- 会话（Redis 为主，表用于查询与追溯）
CREATE TABLE iam_session (
  id                  VARCHAR(40) PRIMARY KEY,      -- sid
  account_id          VARCHAR(32) NOT NULL REFERENCES iam_account(id),
  refresh_token_hash  VARCHAR(128) NOT NULL,
  client_ip           INET,
  user_agent          VARCHAR(256),
  delegation_id       VARCHAR(32),                  -- 代管访问会话才有
  created_at          TIMESTAMPTZ NOT NULL,
  last_active_at      TIMESTAMPTZ NOT NULL,
  expires_at          TIMESTAMPTZ NOT NULL,
  revoked_at          TIMESTAMPTZ,
  revoked_reason      VARCHAR(64)
);

-- 安全策略（键值，带版本）
CREATE TABLE iam_security_policy (
  key         VARCHAR(64) PRIMARY KEY,              -- password / lockout / session / mfa
  value       JSONB       NOT NULL,
  updated_by  VARCHAR(32) NOT NULL,
  version     INT         NOT NULL DEFAULT 1
);

-- 代管访问
CREATE TABLE iam_delegated_access (
  id                    VARCHAR(32) PRIMARY KEY,
  requester_id          VARCHAR(32) NOT NULL REFERENCES iam_account(id),
  target_org_id         VARCHAR(32) NOT NULL REFERENCES iam_org(id),
  reason                TEXT        NOT NULL,
  scope                 JSONB       NOT NULL,       -- 允许访问的资源类型或对象 ID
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
  version               INT         NOT NULL DEFAULT 1,
  CHECK (target_org_id NOT IN ('PLATFORM', 'PUBLIC'))
);
```

另有 SDK 提供的 `sdk_outbox`、`sdk_consumed_event` 两张表（见 2.6）。

### 1.7 认证

#### 登录流程

```mermaid
sequenceDiagram
    participant U as 用户
    participant GW as API 网关
    participant IAM as 账号权限服务
    participant R as Redis
    U->>GW: POST /auth/login（工号、密码）
    GW->>IAM: 转发（公开接口，限流）
    IAM->>IAM: 校验状态、锁定、密码
    alt 需要双因素
        IAM-->>U: 返回 mfa_ticket（5 分钟有效）
        U->>GW: POST /auth/mfa/verify（mfa_ticket、验证码）
        GW->>IAM: 转发
        IAM->>IAM: 校验 TOTP 动态口令
    end
    alt 首次登录或密码过期
        IAM-->>U: 返回 password_change_ticket，只能改密码
    end
    IAM->>R: 写会话（sid、refresh 哈希、空闲计时）
    IAM-->>U: access_token（15 分钟）+ refresh_token（由网关放入 HttpOnly Cookie，见《API网关详细设计》G4）
```

#### 令牌设计

- **签名**：RS256。私钥只在账号权限服务内，公钥通过 `/.well-known/jwks.json` 公开，支持多把密钥并存，便于轮换。算法实现封装在 SDK 的 `TokenCodec` 中，以后改为 SM2 只需替换这一处。
- **access_token**：15 分钟有效，不可续期。
- **refresh_token**：不透明随机串，只存哈希。每次刷新都轮换为新的；旧的再次使用视为泄露，立即吊销整个会话。
- **会话超时**：空闲 30 分钟、绝对 8 小时，以先到为准。

access_token 中的声明：

```json
{
  "iss": "basira-iam",
  "sub": "ACC-100231",
  "sid": "SES-7f3c…",
  "jti": "a1b2…",
  "iat": 1765500000,
  "exp": 1765500900,
  "org_id": "ORG-000012",
  "org_type": "TENANT",
  "acct_type": "ORG",
  "roles": ["ROLE-000081", "ROLE-000082"],
  "authz_ver": 7,
  "amr": ["pwd", "otp"],
  "dlg": null
}
```

令牌里**只放角色，不放权限点**：权限点可能上百个，放进令牌太大，而且无法及时生效。SDK 用本地缓存的“角色 → 权限点”映射算出实际权限（见 2.4）。

#### 吊销与让旧令牌失效

| 场景 | 处理 |
| --- | --- |
| 用户退出、被强制下线、账号停用 | 删除会话；把 `sid` 写入 Redis 黑名单，有效期等于 access_token 的剩余时间。网关和 SDK 校验时查黑名单 |
| 账号的角色被授予或撤销 | `iam_account.authz_version + 1`，并发出 `iam.account.authz-changed` 事件。SDK 发现令牌中的 `authz_ver` 小于当前值，返回 `IAM-AUTH-0006`，前端自动刷新令牌，拿到新角色 |
| 角色的权限点变化 | 发出 `iam.permission.snapshot-changed` 事件，各服务的 SDK 刷新本地映射，不需要用户重新登录 |

#### 安全策略默认值（安全管理员可调）

| 策略 | 默认值 | 等保三级要求 |
| --- | --- | --- |
| 密码长度与复杂度 | 至少 10 位，包含大写、小写、数字、符号中的 3 类 | 复杂度要求 |
| 密码有效期 | 90 天，到期强制修改 | 定期更换 |
| 历史密码 | 不能与最近 5 次相同 | — |
| 登录失败锁定 | 连续 5 次失败，锁定 15 分钟；三员账号锁定后需安全管理员解锁 | 登录失败处理 |
| 会话超时 | 空闲 30 分钟、绝对 8 小时 | 超时自动退出 |
| 并发登录 | 三员和组织管理员只允许 1 个会话，新登录挤掉旧会话；普通账号最多 3 个 | — |
| 双因素 | 三员、组织管理员强制；其他账号可由组织管理员要求开启 | 管理员双因素鉴别 |
| 首次登录 | 强制修改初始密码，管理员强制绑定双因素 | — |

#### 登录名：工号

- 登录名就是工号，存于 `iam_account.employee_no`，**全平台唯一**。账号创建后工号不能修改；人员调到其他组织时，停用原账号，在新组织另建账号。
- 工号由甲方统一分配，全平台不重复。创建账号时如果工号已存在，系统拒绝并提示。
- 系统只做本地认证，不对接外部统一身份认证。

#### 双因素：TOTP

只支持 TOTP 动态口令（RFC 6238），用户在手机上安装验证器 App（如 Google Authenticator、Microsoft Authenticator 或同类国产 App）。

| 项 | 设计 |
| --- | --- |
| 参数 | 6 位数字，30 秒一个步长，校验时允许前后各偏差 1 个步长 |
| 防重放 | 同一个动态口令在有效期内只能用一次，已用过的步长记在 Redis 中 |
| 防暴力猜测 | 连续 5 次动态口令错误，与密码错误一样锁定账号 |
| 绑定 | 首次登录时扫描二维码绑定，绑定前要求连续输入 2 个正确的动态口令 |
| 种子存储 | AES-GCM 加密存储，密钥由配置中心之外的密钥文件或 KMS 管理，不随数据库备份外泄 |
| 恢复码 | 绑定时生成 10 个一次性恢复码，只显示一次；用户自行保存，丢失手机时可以用一个恢复码登录一次 |
| 重置 | 普通账号和组织管理员：由本组织的组织管理员重置（组织管理员本人由安全管理员重置）。三员：由安全管理员重置，安全管理员不能重置自己的，建议至少设 2 名安全管理员。重置后下次登录必须重新绑定 |

重置双因素属于敏感操作，记审计，并通过站内信通知账号本人。

### 1.8 代管访问

#### 状态机

```mermaid
stateDiagram-v2
    [*] --> PENDING_SECURITY: 系统管理员提交申请
    PENDING_SECURITY --> PENDING_ORG: 安全管理员审核通过
    PENDING_SECURITY --> REJECTED: 安全管理员驳回
    PENDING_ORG --> ACTIVE: 组织管理员同意
    PENDING_ORG --> REJECTED: 组织管理员拒绝
    PENDING_SECURITY --> CANCELLED: 申请人撤回
    PENDING_ORG --> CANCELLED: 申请人撤回
    ACTIVE --> EXPIRED: 到期
    ACTIVE --> REVOKED: 组织管理员或安全管理员提前终止
    REJECTED --> [*]
    CANCELLED --> [*]
    EXPIRED --> [*]
    REVOKED --> [*]
```

- 审核和同意的人不能是申请人本人。待审核超过 24 小时未处理，自动变为 `CANCELLED`。
- 每次状态变化都发出 `iam.delegation.*` 事件。通知交付服务据此给下一步处理人生成待办，或通知申请人。

#### 临时令牌

授权进入 `ACTIVE` 后，申请人调用 `POST /delegations/{id}/token` 换取临时令牌：

- `org_id` 为目标组织，`dlg` 声明里写明授权 ID、原组织（`PLATFORM`）、`read_only`、访问范围；
- 有效期不超过授权的 `expires_at`，并且不能刷新，到期需要重新换取；
- 授权被提前终止时，相关会话立即进入黑名单。

```json
"dlg": {
  "grant_id": "DLG-000045",
  "home_org": "PLATFORM",
  "read_only": true,
  "scope": { "resources": ["alert", "report"], "object_ids": ["ALT-88231"] }
}
```

两层拦截，任意一层生效即可：

- **网关**：带 `dlg` 的令牌，凡是 `POST/PUT/PATCH/DELETE` 请求一律拒绝；
- **SDK**：数据拦截器拒绝写操作，并按 `scope` 过滤可访问的资源。

另外，前端在代管会话中显示醒目的提示条。所有操作的审计记录都带 `delegation_grant_id`。

### 1.9 接口清单

对外接口经网关访问。所有写接口要求 `Idempotency-Key` 请求头。

**认证（公开接口，网关单独限流）**

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/auth/login` | 工号、密码登录 |
| POST | `/auth/mfa/verify` | 双因素校验 |
| POST | `/auth/password/change` | 修改密码（含首次登录强制修改） |
| POST | `/auth/refresh` | 刷新令牌 |
| POST | `/auth/logout` | 退出登录 |
| GET | `/.well-known/jwks.json` | 公钥 |

**平台管理（三员使用）**

| 方法 | 路径 | 权限点 |
| --- | --- | --- |
| POST / GET | `/orgs` | `iam.org:create` / `iam.org:read` |
| POST | `/orgs/{id}/disable`、`/orgs/{id}/archive` | `iam.org:disable` |
| POST / GET | `/accounts` | `iam.account:create` / `iam.account:read` |
| POST | `/accounts/{id}/disable`、`/accounts/{id}/unlock` | `iam.account:disable` / `iam.account:unlock` |
| PUT | `/accounts/{id}/platform-roles` | `iam.role:grant-platform` |
| PUT | `/orgs/{id}/org-admins` | `iam.role:grant-platform` |
| PUT | `/public-curators` | `iam.role:grant-platform`（设置公共数据管理员的完整列表，2026-12-15 补充） |
| GET | `/permissions`（全部权限点）、`/role-templates`、`/role-templates/{id}` | `iam.role-template:manage` |
| PUT | `/role-templates/{id}`：`{expected_version, name?, permissions}`，permissions 为完整列表 | `iam.role-template:manage` |
| GET | `/security-policies`、`/security-policies/{key}`（返回 `limits`：各字段允许范围） | `iam.policy:manage` |
| PUT | `/security-policies/{key}`：`{expected_version, value}`，value 整体替换、字段齐全；超出范围或空闲超时长于会话最长时间返回 SDK-VALID-0001（2026-12-17 实现） | `iam.policy:manage` |
| POST | `/sessions/{sid}/revoke` | `iam.session:revoke` |

**组织管理（组织管理员使用，自动限定在本组织）**

| 方法 | 路径 | 权限点 |
| --- | --- | --- |
| POST / GET | `/org/accounts` | `iam.org-account:create` / `iam.org-account:read` |
| POST | `/org/accounts/{id}/disable`、`/org/accounts/{id}/reset-password` | `iam.org-account:disable` |
| GET | `/org/permissions`（能放进自定义角色的权限点） | `iam.org-role:manage` |
| GET | `/org/roles`、`/org/roles/{id}`（带权限点列表、持有人数） | `iam.org-role:manage` |
| POST | `/org/roles`：`{code, name, permissions}` | `iam.org-role:manage` |
| PUT | `/org/roles/{id}`：`{expected_version, name?, permissions?, status?}`，只能改自定义角色 | `iam.org-role:manage` |
| PUT | `/org/accounts/{id}/roles` | `iam.org-role:grant` |

角色模板与自定义角色的规则（2026-12-17 实现）：

- 模板只能包含组织范围（ORG）、未废弃的权限点；组织管理类（`org_grantable=false`）只能放进 ORG_ADMIN 模板。保存后同步到所有组织由该模板生成的预置角色（名称、权限点），自定义角色不受影响；返回 `added`、`removed`、`roles_synced`。
- 从模板中去掉的权限点记入 `iam_role_template_exclusion`，服务重新注册权限点时不按代码中的预置补回；再加回时删除记录。`GET /role-templates/{id}` 的 `excluded` 列出这些权限点。
- 自定义角色编码为 2–32 位大写字母、数字、下划线，以字母开头，ID 为 `<组织ID>:<编码>`；不能与模板编码、`PUBLIC_CURATOR`、平台角色重名（IAM-VALID-0008）。只能选 `scope=ORG`、`org_grantable=true`、未废弃的权限点（SoD-6，IAM-VALID-0007）；只有业务组织可以创建（SoD-8）。
- 自定义角色停用（`status=DISABLED`）后不进入权限快照，持有人立即失去这些权限，也不能再授予；预置角色只能通过模板修改（IAM-VALID-0006）。
- 修改带 `expected_version`，不一致返回 SDK-CONFLICT-0001。每次修改递增权限快照版本；审计操作 `iam.role-template:update`、`iam.org-role:create`、`iam.org-role:update`。

**代管访问**

| 方法 | 路径 | 权限点 |
| --- | --- | --- |
| POST | `/delegations` | `iam.delegation:request` |
| POST | `/delegations/{id}/review` | `iam.delegation:review` |
| POST | `/delegations/{id}/approve` | `iam.delegation:approve`（仅目标组织） |
| POST | `/delegations/{id}/revoke` | `iam.delegation:review` 或 `iam.delegation:approve` |
| POST | `/delegations/{id}/token` | 申请人本人，且授权为 ACTIVE |
| GET | `/delegations` | 按角色返回相关记录 |

**当前用户**

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/me` | 当前账号、组织、角色、权限点（前端据此控制菜单） |
| POST / DELETE | `/me/mfa` | 绑定、解绑双因素 |
| GET | `/me/sessions` | 查看自己的登录会话 |

**内部接口（只接受服务令牌，网关不对外暴露）**

| 方法 | 路径 | 调用方 |
| --- | --- | --- |
| GET | `/internal/accounts?org_id=&role_code=&status=ACTIVE` | 业务服务（查审批候选人） |
| GET | `/internal/permission-snapshot?since_version=` | SDK（拉取“角色 → 权限点”映射） |
| GET | `/internal/accounts/{id}/authz` | SDK（查询账号当前的 authz_version 与状态） |
| POST | `/internal/permissions/register` | 各服务启动时注册权限点 |
| POST | `/internal/service-token` | 各服务获取服务令牌（client_credentials） |

### 1.10 对外事件

全部通过 outbox 发布，事件结构见 2.6。

| 事件 | 触发 | 主要订阅方 |
| --- | --- | --- |
| `iam.org.created` / `iam.org.disabled` | 组织开通或停用 | 业务服务、数据/知识服务、模型引擎服务、通知交付服务 |
| `iam.account.created` / `iam.account.disabled` | 账号变化 | 通知交付服务（站内信） |
| `iam.account.authz-changed` | 角色授予或撤销 | 所有服务的 SDK |
| `iam.permission.snapshot-changed` | 角色权限点或模板变化 | 所有服务的 SDK |
| `iam.session.revoked` | 强制下线、停用 | 通知交付服务（断开 WebSocket） |
| `iam.delegation.requested` / `reviewed` / `activated` / `ended` | 代管访问状态变化 | 通知交付服务（待办与通知） |

账号权限服务的所有管理操作、登录成功与失败、锁定与解锁都会发审计事件，其中授权、停用、代管访问属于敏感操作，走 outbox。

### 1.11 安装初始化

1. 安装脚本创建 `PLATFORM`、`PUBLIC` 两个组织，以及三个内置平台角色。
2. 创建 3 个初始账号，分别授予系统管理员、安全管理员、安全审计员。初始密码分别交给三个人，首次登录必须修改密码并绑定双因素。
3. 各服务首次启动时注册权限点；安全管理员在管理台确认角色模板。
4. 初始化脚本只能执行一次，执行记录写入审计。

---

### 1.12 第一期补充（2026-12-16）

**组织设置（第 31 项）。**

- 迁移 V4：`iam_org.settings`（JSONB）。目前只有 `workbench_watermark`（工作台水印，默认关闭）。
- 接口（权限 `iam.org-setting:manage`，预置给 ORG_ADMIN，敏感）：
  - `GET /org/settings`：本组织设置，带默认值。
  - `PUT /org/settings`：只传要改的键，记审计。
- `/me` 返回 `org_settings`，成员下次读取 `/me`（登录、刷新页面）时生效。
- 管理台“组织设置”页修改；工作台按设置显示水印。

**其他服务新增的权限点**（各服务的 `permissions.yml`，启动时注册）：

- `source.search:review`：查看本组织所有人的外部搜索记录。
- `me.voiceprint:read`：查看本组织声纹库。
- `me.voiceprint:enroll`：登记和解除声纹。
- `me.copilot:use`：使用问答和报告起草。
- `me.copilot:audit`：查看本组织所有人的问答记录。
- `data.projection:manage`：查看和重建检索、图遍历投影。

**服务身份需要补充的权限点：** `svc:basira-data` 需要 `me.model:invoke`（生成语义检索的查询向量）。

## 2. 公共 SDK

### 2.1 模块划分

Maven 多模块，统一版本，业务服务只需引入 starter：

| 模块 | 内容 |
| --- | --- |
| `basira-sdk-bom` | 统一依赖版本 |
| `basira-sdk-core` | 错误码、异常、统一响应、ID 生成、时间工具、加密封装（`TokenCodec`、`FieldCipher`、`PasswordHasher`）、实体匹配键归一化规则（`MatchKeys`，模型引擎和数据/知识服务共用） |
| `basira-sdk-context` | 请求上下文、上下文在线程池、Feign、消息之间的传递 |
| `basira-sdk-security` | 令牌校验、权限判断、`@RequirePermission`、服务令牌 |
| `basira-sdk-data` | MyBatis-Plus 组织数据拦截器、PostgreSQL RLS 辅助、乐观锁 |
| `basira-sdk-event` | 事件结构、outbox、消息发布与幂等消费、死信 |
| `basira-sdk-audit` | 审计事件结构、`@Audited`、审计发布 |
| `basira-sdk-task` | 统一异步任务模型和状态机 |
| `basira-sdk-web` | 全局异常处理、幂等请求、分页、接口规范 |
| `basira-sdk-doc`（2026-12-16 新增，按需引入，不在 starter 中） | 文档处理：`PdfText`（阿拉伯文字形连写、双向文字重排、多字体回退、从右到左右对齐，基于 ICU4J）、`Docx`（直接生成 OOXML 的 Word 文档，支持 `bidi`/`rtl`、页眉、页码）、`TextExtract`（PDF 按页、DOCX 文字提取，有大小上限，不解析 DTD）。业务服务（报告 PDF、Word）、通知交付服务（水印）、模型引擎（文字提取）使用 |
| `basira-spring-boot-starter` | 自动装配以上全部模块 |

### 2.2 请求上下文

```java
public final class BasiraContext {
    String traceId;
    ActorType actorType;          // USER | SERVICE
    String actorId;               // 账号 ID 或服务名
    String orgId;                 // 当前生效的组织（代管时为目标组织）
    OrgType orgType;              // PLATFORM | PUBLIC | TENANT
    Set<String> roles;
    Set<String> permissions;      // 由 SDK 计算，不来自令牌
    Delegation delegation;        // 代管访问信息，可为空
    String clientIp;
}
```

**传递规则：**

| 场景 | 方式 |
| --- | --- |
| HTTP 入口 | Servlet 过滤器校验 `Authorization` 中的令牌，构建上下文 |
| 服务间同步调用 | Feign 拦截器转发原用户令牌和 `X-Trace-Id`，下游以同一用户身份执行 |
| 线程池、`@Async` | 使用 TransmittableThreadLocal，SDK 提供包装好的线程池 |
| 发送消息 | 自动写入消息头：`event_id`、`trace_id`、`org_id`、`actor_type`、`actor_id`、`delegation_grant_id` |
| 消费消息 | 以服务身份（SERVICE）执行，`org_id` 取自消息头，处理完清理上下文 |

**没有上下文时一律拒绝（fail closed）**：数据拦截器、权限判断在取不到上下文时抛出异常，而不是默认放行。

### 2.3 令牌校验

- 网关和 SDK 都用 JWKS 公钥校验签名、有效期、签发者，并查询 Redis 中的会话黑名单。公钥在本地缓存 10 分钟；遇到未知 `kid` 时立即刷新。
- 服务调用服务、处理消息时使用**服务令牌**：`acct_type=SERVICE`，由 `/internal/service-token` 签发，有效期 10 分钟，SDK 自动续期。服务令牌不带 `org_id`；组织由消息头指定，并且只有服务身份可以这样做。
- 用户令牌中的 `authz_ver` 小于账号当前值时，返回 `IAM-AUTH-0006`，提示前端刷新令牌。SDK 缓存每个账号的 `authz_version`（最长 60 秒），并在收到 `iam.account.authz-changed` 事件时立即失效。

### 2.4 权限判断

```java
@RequirePermission("biz.approval:act")
public void approve(String reportId) { ... }
```

- **计算方式**：当前权限 = 令牌中各角色的权限点并集。“角色 → 权限点”映射从 `/internal/permission-snapshot` 拉取，按版本号增量更新，收到 `iam.permission.snapshot-changed` 时刷新。
- **代管会话**：额外检查 `dlg.scope`；只读授权下，所有写操作都拒绝。
- **启动校验**：扫描所有 `@RequirePermission`，用到的权限码必须在本服务的 `permissions.yml` 中声明，否则启动失败。
- **拒绝时**：返回 `IAM-PERM-0001`，并发出 `outcome=DENIED` 的审计事件。

服务内的权限声明文件示例：

```yaml
# business-service: src/main/resources/permissions.yml
permissions:
  - code: biz.report:submit
    name: 提交报告审批
    scope: ORG
    org_grantable: true
    sensitive: false
  - code: biz.approval:act
    name: 审批操作
    scope: ORG
    org_grantable: true
    sensitive: true
```

### 2.5 组织数据隔离

#### 实体声明

```java
@OrgScoped(publicReadable = true)   // 表中必须有 org_id 列
@TableName("intel_item")
public class IntelItem { ... }
```

#### 拦截规则（MyBatis-Plus `InnerInterceptor`）

| 操作 | 改写 |
| --- | --- |
| SELECT | 追加 `org_id IN (:ctxOrg, 'PUBLIC')`；`publicReadable = false` 的表只追加 `org_id = :ctxOrg` |
| INSERT | 强制写入 `org_id = :ctxOrg`。调用方传入的 `org_id` 与上下文不一致时拒绝。写入 `PUBLIC` 只允许持有 `data.public:write` 的服务身份（信源服务、模型引擎服务） |
| UPDATE / DELETE | 追加 `org_id = :ctxOrg`；`PUBLIC` 数据只有持有 `data.public:write` 的服务能修改 |
| 代管只读会话 | 拒绝所有 INSERT / UPDATE / DELETE |

- **跨组织例外**：只有标注 `@CrossOrgAccess(reason = "...")` 的方法可以跳过拦截，仅供平台级任务使用（例如组织归档）。每次调用都会记审计；代码评审和 CI 扫描会列出所有使用点。
- **兜底**：开启 PostgreSQL 行级安全。SDK 在每个事务开始时执行 `SET LOCAL app.org_id = :ctxOrg`，表上的策略为 `USING (org_id = current_setting('app.org_id') OR org_id = 'PUBLIC')`。服务连接数据库用的账号不能是表的所有者，否则 RLS 不生效。
- **不适用的存储**：图数据库、Elasticsearch、向量库没有拦截器，由数据/知识服务的查询层显式加组织条件。SDK 为这些客户端提供 `OrgFilter.current()` 工具方法，统一取当前生效的组织范围。

### 2.6 事件与 outbox

#### 事件结构

```json
{
  "event_id": "01JF8Z…",
  "type": "report.approved",
  "schema_version": 1,
  "occurred_at": "2026-12-12T08:30:00Z",
  "producer": "business-service",
  "trace_id": "4bf92f35…",
  "org_id": "ORG-000012",
  "actor": { "type": "USER", "id": "ACC-100231" },
  "delegation_grant_id": null,
  "data": { "report_id": "RPT-0091" }
}
```

#### outbox 与幂等消费

```sql
CREATE TABLE sdk_outbox (
  id               BIGSERIAL    PRIMARY KEY,
  event_id         VARCHAR(40)  NOT NULL UNIQUE,
  topic            VARCHAR(128) NOT NULL,
  msg_key          VARCHAR(128),
  headers          JSONB        NOT NULL,
  payload          JSONB        NOT NULL,
  status           VARCHAR(16)  NOT NULL,          -- PENDING | SENT | FAILED
  attempts         INT          NOT NULL DEFAULT 0,
  next_attempt_at  TIMESTAMPTZ  NOT NULL,
  created_at       TIMESTAMPTZ  NOT NULL
);

CREATE TABLE sdk_consumed_event (
  event_id     VARCHAR(40) NOT NULL,
  consumer     VARCHAR(96) NOT NULL,
  consumed_at  TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (event_id, consumer)
);
```

- 业务代码调用 `EventPublisher.publish(event)`，事件和业务数据在同一个本地事务里写入 `sdk_outbox`。
- 后台投递线程把 `PENDING` 记录发到消息队列，失败按指数退避重试（最长间隔 10 分钟），**不放弃**：消息队列恢复前一直保留为 `PENDING`，只有本身无法发送的记录（例如内容无法序列化）标记为 `FAILED`（2026-12-27 按实现修正，原写“超过 10 次标记 FAILED”）。
- 发送恢复（2026-12-27，运行环境实测第 3 批第 24 项）：失败之后的第一次成功发送，把所有退避中的记录改为立即可发，下一轮按 id 顺序发出。否则旧记录要等满退避时间，新记录先发出，审计会误报断档。
- 消费者继承 `IdempotentConsumer`：先在 `sdk_consumed_event` 中登记，已存在则跳过；处理失败按配置重试，最终进入死信队列，管理台可以查看和重放。
- 死信接口由 SDK 在每个服务中统一提供（2026-12-15 补充）：`GET /admin/dead-letters`、`POST /admin/dead-letters/{id}/replay`、`POST /admin/dead-letters/{id}/discard`，权限点 `<服务>.dead-letter:manage`，预置给 SYS_ADMIN，重放和丢弃记审计。管理台按服务汇总显示。
- 死信实现（2026-12-17）：
  - 消费失败重试用尽后由 Spring Kafka 转入 `<主题>-dlt`。死信主题由订阅同一主题的各服务共用，每个服务的收集器（`DeadLetterCollector`，消费组 `<服务消费组>-dlt-collector`）只保留消息头 `kafka_dlt-original-consumer-group` 属于本服务的，写入本服务库的 `sdk_dead_letter`（同一条重复收到时忽略）。
  - 服务提供 `DeadLetterReplayer` Bean 后 SDK 启用接口；权限点为本服务 permissions.yml 中声明的 `<域>.dead-letter:manage`（必须声明且只能一个）。列表返回各状态条数，详情含消息头、内容、堆栈。
  - 重放交给本服务的处理逻辑在本服务内重新处理（不重新发到原主题，其他服务不受影响）；失败仍为 NEW 并记录错误，返回 SDK-STATE-0003。丢弃须写原因。审计操作 `sdk.dead-letter:replay`、`sdk.dead-letter:discard`。
  - 处理过的保留 30 天；重放中进程退出留下的 REPLAYING 10 分钟后退回 NEW。
- 语义为“至少一次投递 + 幂等消费”。
- **事件顺序（2026-12-27 约定，评审 R8 §4 第 6 条）**：平台**不保证**事件顺序。`EventPublisher.publish` 的分区键只保证 Kafka 内同一分区，但 outbox 退避重试、多实例并行发送、消费失败重试都可能让同一对象的事件乱序到达。约定：
  - 消费者不得依赖事件的先后顺序，以本服务数据库的当前状态或事件中的版本号为准；
  - 成对的“开始/结束”类事件（签发与撤销、启用与停用、存储与归档）中，“结束”先到时要留下记录，让之后到达的“开始”失效；
  - 已核对的消费方（2026-12-27）：
    - 通知服务：报告签发与撤销、跨组织批准与撤销。撤销先到时留一条已撤销记录，之后到达的签发和跨组织批准不再分发、不再授权（已修复）。
    - 模型引擎：素材入库与改密级、更正语种。入库建作业时改为读取数据服务的当前密级和语种（已修复。原来用入库事件里的值，改密级的事件先到时，作业按旧的较低密级路由，可能送到密级上限更低的外部模型）。
    - 不受顺序影响：本体发布（按版本号取最大）；组织停用与归档（只会单向变化，没有恢复事件）；关注范围、告警规则变化（只清缓存）；图谱投影（队列按对象去重，投影时读当前状态）；结论到期、代管、上传拒绝（只发通知）。
  - 新增消费方时按此约定检查。
- 已投递的 outbox 记录保留 7 天后清理。

### 2.7 审计

#### 审计事件结构

```json
{
  "audit_id": "01JF90…",
  "occurred_at": "2026-12-12T08:31:02Z",
  "service": "business-service",
  "trace_id": "4bf92f35…",
  "actor": { "type": "USER", "id": "ACC-100231", "org_id": "ORG-000012",
             "roles": ["ROLE-000082"], "ip": "10.2.3.4", "user_agent": "…" },
  "delegation_grant_id": null,
  "org_id": "ORG-000012",
  "action": "biz.approval:act",
  "object": { "type": "report", "id": "RPT-0091" },
  "outcome": "SUCCESS",
  "reason": "符合签发条件",
  "changes": { "status": ["REVIEWING", "APPROVED"] },
  "level": "SENSITIVE",
  "producer_instance": "business-service/7f9c2a",
  "producer_seq": 18342
}
```

- `outcome`：`SUCCESS` / `FAILURE` / `DENIED`。
- `changes` 只记录变化的字段。标注 `@Sensitive` 的字段（如手机号）只记录“已修改”，不记录明文。
- `org_id` 是被操作数据的归属组织。组织管理员按它查询本组织审计；安全审计员查全部。

#### 使用方式

```java
@Audited(action = "biz.approval:act", objectType = "report", objectId = "#reportId")
@RequirePermission("biz.approval:act")
public void approve(String reportId, String reason) { ... }
```

- **普通操作**：方法执行后，异步发到消息队列。发送失败时先写本地磁盘缓冲，恢复后补发，不影响业务。
- **敏感操作**（权限点 `sensitive=true`）：在同一事务内写入 outbox，保证业务成功时审计一定送达。
- **自动审计**：权限拒绝、登录成功与失败、代管访问期间的所有请求，由 SDK 自动发送，不需要业务代码标注。

### 2.8 异步任务

```sql
CREATE TABLE sdk_task (
  id           VARCHAR(40)  PRIMARY KEY,
  org_id       VARCHAR(32)  NOT NULL,
  type         VARCHAR(64)  NOT NULL,              -- asr.transcribe / source.fetch …
  status       VARCHAR(16)  NOT NULL,              -- QUEUED | RUNNING | SUCCEEDED | FAILED | CANCELLED
  progress     SMALLINT     NOT NULL DEFAULT 0,    -- 0–100
  attempts     INT          NOT NULL DEFAULT 0,
  max_attempts INT          NOT NULL DEFAULT 3,
  input_ref    JSONB,
  result_ref   JSONB,
  error_code   VARCHAR(32),
  error_msg    TEXT,
  created_by   VARCHAR(32)  NOT NULL,
  created_at   TIMESTAMPTZ  NOT NULL,
  started_at   TIMESTAMPTZ,
  finished_at  TIMESTAMPTZ,
  version      INT          NOT NULL DEFAULT 1
);
```

- 表放在执行任务的服务自己的库里，带 `org_id`，同样受组织隔离。
- 状态只能按 `QUEUED → RUNNING → SUCCEEDED / FAILED / CANCELLED` 流转，`FAILED` 可重试回到 `QUEUED`；SDK 的 `TaskService` 负责校验。
- 每个服务统一暴露 `GET /tasks/{id}`、`GET /tasks?type=&status=`、`POST /tasks/{id}/cancel`。
- 状态变化发出 `task.status-changed` 事件，通知交付服务据此推送进度给前端。

### 2.9 接口规范与错误码

**统一响应：**

```json
{ "code": "OK", "message": "success", "data": { }, "trace_id": "4bf92f35…" }
```

**错误码格式**：`<服务>-<类别>-<四位编号>`，HTTP 状态码与类别对应：

| 类别 | HTTP | 示例 |
| --- | --- | --- |
| `AUTH` 认证 | 401 | `IAM-AUTH-0001` 令牌无效；`IAM-AUTH-0006` 授权已变化，需要刷新令牌 |
| `PERM` 权限 | 403 | `IAM-PERM-0001` 缺少权限点；`IAM-PERM-0002` 违反职责分离 |
| `ORG` 组织隔离 | 403 | `SDK-ORG-0001` 没有组织上下文；`SDK-ORG-0002` 跨组织写入 |
| `VALID` 参数 | 400 | `IAM-VALID-0003` 密码不符合策略 |
| `STATE` 状态冲突 | 409 | `IAM-STATE-0002` 代管授权已失效 |
| `CONFLICT` 并发 | 409 | `SDK-CONFLICT-0001` 版本号不一致 |
| `LIMIT` 限流 | 429 | `GW-LIMIT-0001` |
| `SYS` 系统错误 | 500 | `SDK-SYS-0001` 未知错误（详情只写日志，不返回给客户端） |

**幂等写接口**：所有 `POST/PUT/PATCH/DELETE` 要求 `Idempotency-Key` 请求头。SDK 以“账号 + 键”为维度，在 Redis 中缓存结果 24 小时；同一个键重复提交直接返回第一次的结果。

**请求头约定：**

| 请求头 | 说明 |
| --- | --- |
| `Authorization: Bearer <jwt>` | 用户令牌或服务令牌 |
| `X-Trace-Id` | 链路 ID，网关生成，全程传递 |
| `Idempotency-Key` | 写请求幂等键 |

---

## 3. 测试与验收

以下测试是账号权限服务和 SDK 的上线前提，全部进入 CI：

| 类别 | 内容 |
| --- | --- |
| 组织隔离 | 用两个组织的数据跑全部查询、修改、删除，断言看不到也改不了对方数据；没有上下文时断言请求被拒绝；`PUBLIC` 数据只读 |
| 权限矩阵快照 | 每个角色 × 每个权限点的放行结果生成快照文件，任何放宽或收紧都必须更新快照，评审时可以直接看到差异 |
| 职责分离 | SoD-1 到 SoD-7 逐条验证，包括自己给自己授权、三员兼任、删除最后一个安全管理员等 |
| 认证安全 | 锁定与解锁、密码策略、双因素、refresh 令牌重放、强制下线后旧令牌立即失效、角色变化后旧令牌返回 `IAM-AUTH-0006` |
| 代管访问 | 完整状态流转；只读会话无法写入；超出 `scope` 被拒绝；提前终止后立即失效；审计记录带授权 ID |
| 启动校验 | 未声明的权限码导致启动失败 |
| 事件 | outbox 在业务回滚时不发送；重复消费只处理一次；死信可重放 |

---

## 4. 待确认事项

- [x] 双因素方式：只用 TOTP（2026-12-12 确认）。
- [x] 账号标识：登录名使用工号，全平台唯一（2026-12-12 确认）。
- [x] 统一身份认证：甲方没有，系统只做本地认证（2026-12-12 确认）。
- [x] 工号全平台不重复，直接用工号登录（2026-12-12 确认）。
- [x] 安全策略采用 1.7 中的默认值，上线后安全管理员可在管理台调整（2026-12-12 确认）。

## 5. 实现补充（2026-12-17）

### 5.1 本人账号安全

| 接口 | 说明 |
|---|---|
| `GET /me/mfa` | 是否必须启用、是否已绑定、绑定时间、剩余恢复码 |
| `POST /me/mfa {password, code}` | 确认身份（密码；已绑定时还要动态口令或恢复码）后开始绑定或更换，返回 otpauth 地址和种子 |
| `POST /me/mfa/confirm {code}` | 用新种子的第一个口令确认；原验证器和恢复码作废，**本人其他会话下线**，返回新的恢复码（只显示一次） |
| `POST /me/mfa/recovery-codes` | 确认身份后重新生成恢复码 |
| `DELETE /me/mfa {password, code}` | 解除绑定；`mfa_required` 的账号不能解除（`iam.mfa.required`） |
| `GET/PUT /me/contact` | 本人手机号、邮箱（字段加密保存） |

代管会话和服务身份不能调用（`iam.me.delegated`）。确认身份失败计入登录失败次数（与登录共用锁定策略），错误码 IAM-VALID-0009。

### 5.2 联系方式

手机号去掉空格和连字符后为 `+?\d{5,20}`，邮箱转为小写。列表接口只返回脱敏值（`138****8000`、`a***@example.cn`）。查看明文：平台 `GET /accounts/{id}/contact`（`iam.account:contact`，系统管理员），本组织 `GET /org/accounts/{id}/contact`（`iam.org-account:read`），都记审计。

### 5.3 服务客户端管理

| 接口 | 权限点 |
|---|---|
| `GET /service-clients[/{id}]` | `iam.service-client:manage` 或 `:grant` |
| `POST /service-clients {id, description}` | `iam.service-client:manage`（系统管理员）。id 为 `[a-z][a-z0-9-]{2,47}`，返回一次性密钥 |
| `POST /service-clients/{id}/rotate-secret {grace_hours}` | 同上。旧密钥在宽限期（0–168 小时，默认 24）内仍可换取令牌，便于滚动更新 |
| `POST /service-clients/{id}/disable`、`/enable` | 同上 |
| `PUT /service-clients/{id}/permissions {expected_version, permissions}` | `iam.service-client:grant`（安全管理员）。只能授予已注册、未废弃的权限点 |

三员分立：系统管理员管理客户端（创建、轮换、启停），安全管理员决定它的权限。变更发出 `iam.service-client.*` 事件。

### 5.4 应急与组织归档

- `POST /sessions/revoke-all {reason, org_id?}`（`iam.session:revoke-all`，安全管理员）：撤销全平台或某组织的全部会话，保留调用人当前会话。
- `POST /orgs/{id}/archive`（`iam.org:disable`）：只有已停用的业务组织可以归档；状态改为 ARCHIVED，发出 `iam.org.archived`。数据服务收到后把该组织数据设为只读、删除检索和图谱投影、停用知识库资料。
- 修正：停用组织的账号此前仍能登录，现在登录被拒（ACCOUNT_DISABLED，原因 ORG_DISABLED），刷新令牌时撤销该组织的非代管会话。

### 5.5 密钥轮换

- 令牌签名密钥文件可以是单个 JWK 或 JWK Set；`iam.signing-kid` 指定签名用的密钥，其他密钥只用于校验。JWKS 接口发布全部公钥。轮换：先加入新密钥（旧密钥仍签名）→ 各服务刷新公钥后切换 `signing-kid` → 旧令牌全部过期后删除旧密钥。
- 字段加密密钥轮换：后台任务（启动 2 分钟后，每 10 分钟）把不是当前密钥加密的 MFA 种子、联系方式重新加密，每批 200 条，比较后更新，多实例安全。

### 5.6 SDK 补充

- `@RequirePermission` 可以列多个权限点，满足任一即可。
- 结构化日志：`LOGGING_STRUCTURED_FORMAT_CONSOLE=com.basira.sdk.context.log.BasiraJsonLogFormatter` 时输出 JSON（含 trace_id、actor_id、org_id），密码、密钥、令牌、动态口令、Cookie、预签名地址的签名参数一律脱敏。
- 追踪编号优先取 W3C `traceparent`，其次 `X-Trace-Id`，都没有时生成。
- Kafka：消费者总是关闭自动建主题；设置 `KAFKA_SASL_USERNAME` 时启用 SCRAM-SHA-512（密码来自 `KAFKA_SASL_PASSWORD` 或 `_FILE`）。
- 数据库迁移可以由部署任务执行（`com.basira.sdk.starter.migrate.MigrateMain`），服务启动时只检查数据库版本不落后于代码（落后则拒绝启动）。
