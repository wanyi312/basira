-- 管理员凭据重置须第二人确认（评审 Z05、阶段 0 第 0-5 项）：
-- 安全管理员申请 → 系统管理员或安全审计员确认（不能是申请人或被重置人）→ 申请人执行，新的一次性密码只显示一次。
-- 不保存密码；申请 24 小时内未确认、确认后 1 小时内未执行即失效。
CREATE TABLE iam_credential_reset (
  id            VARCHAR(32)  PRIMARY KEY,
  account_id    VARCHAR(32)  NOT NULL REFERENCES iam_account(id),
  requested_by  VARCHAR(32)  NOT NULL REFERENCES iam_account(id),
  reason        VARCHAR(2000) NOT NULL,
  status        VARCHAR(16)  NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED', 'DONE', 'EXPIRED')),
  decided_by    VARCHAR(32)  REFERENCES iam_account(id),
  decided_at    TIMESTAMPTZ,
  done_at       TIMESTAMPTZ,
  expires_at    TIMESTAMPTZ  NOT NULL,
  created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
  CHECK (decided_by IS NULL OR (decided_by <> requested_by AND decided_by <> account_id)),
  CHECK (requested_by <> account_id)
);
-- 同一账号同时只能有一个进行中的申请
CREATE UNIQUE INDEX uk_credential_reset_open ON iam_credential_reset (account_id) WHERE status IN ('PENDING', 'APPROVED');
