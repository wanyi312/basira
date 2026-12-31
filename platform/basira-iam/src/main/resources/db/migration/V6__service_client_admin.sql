-- 服务凭据由管理台维护（2026-12-17）：系统管理员创建、轮换密钥、停用，安全管理员设置权限点。
-- 轮换密钥后旧密钥在宽限期内仍可换取服务令牌，留出时间更新服务的 Secret 并重启。
ALTER TABLE iam_service_client
  ADD COLUMN description        VARCHAR(200),
  ADD COLUMN prev_secret_hash   VARCHAR(255),
  ADD COLUMN prev_valid_until   TIMESTAMPTZ,
  ADD COLUMN secret_rotated_at  TIMESTAMPTZ,
  ADD COLUMN last_token_at      TIMESTAMPTZ,
  ADD COLUMN updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
  ADD COLUMN version            INT         NOT NULL DEFAULT 1;

-- 组织归档时间（停用后才能归档；归档后不能恢复）
ALTER TABLE iam_org ADD COLUMN archived_at TIMESTAMPTZ;
