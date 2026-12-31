-- 三员登录失败按“账号 + 来源 IP”计数（评审 R8-P14、R8-D03）：
-- 同一来源连续失败达到上限只锁该来源，不自动解锁，由安全管理员解锁；外人无法凭工号把三员整个锁住。
CREATE TABLE iam_login_source_lock (
  account_id  VARCHAR(32)  NOT NULL REFERENCES iam_account(id),
  client_ip   VARCHAR(64)  NOT NULL,
  failures    INT          NOT NULL DEFAULT 0,
  locked_at   TIMESTAMPTZ,
  updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
  PRIMARY KEY (account_id, client_ip)
);
