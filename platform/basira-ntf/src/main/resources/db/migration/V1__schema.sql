-- 通知交付服务。设计见《通知交付服务详细设计》第 8 章。
-- 迁移以表所有者身份执行；应用账号 ${app_role} 只获得下面显式列出的表的读写权限（分区表的子分区不授权，
-- 应用只能经父表访问，行级安全才对它生效）。

-- ---------- 公共 SDK 的表（sdk-schema.sql） ----------
CREATE TABLE sdk_outbox (
  id               BIGSERIAL    PRIMARY KEY,
  event_id         VARCHAR(40)  NOT NULL UNIQUE,
  topic            VARCHAR(128) NOT NULL,
  msg_key          VARCHAR(128),
  headers          JSONB        NOT NULL,
  payload          JSONB        NOT NULL,
  status           VARCHAR(16)  NOT NULL,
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

-- ---------- 消息与收件记录（按月分区，保留 180 天） ----------
-- 分区表的主键必须包含分区键，因此主键为 (id, created_at)；同一事件不重复处理由 sdk_consumed_event 保证。
-- 标题和摘要不落库：按 category + params 在读取时用读者的界面语言渲染。
CREATE TABLE ntf_message (
  id            VARCHAR(40) NOT NULL,
  org_id        VARCHAR(32) NOT NULL,
  category      VARCHAR(32) NOT NULL,
  level         VARCHAR(12) NOT NULL CHECK (level IN ('INFO', 'NORMAL', 'IMPORTANT', 'CRITICAL')),
  params        JSONB       NOT NULL DEFAULT '{}',
  target        JSONB,
  source_event  VARCHAR(40) NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (id, created_at)
) PARTITION BY RANGE (created_at);
CREATE INDEX ix_message_source ON ntf_message (source_event);

CREATE TABLE ntf_recipient (
  message_id   VARCHAR(40) NOT NULL,
  account_id   VARCHAR(32) NOT NULL,
  org_id       VARCHAR(32) NOT NULL,
  read_at      TIMESTAMPTZ,
  pushed_at    TIMESTAMPTZ,
  created_at   TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (message_id, account_id, created_at)
) PARTITION BY RANGE (created_at);
CREATE INDEX ix_recipient_account ON ntf_recipient (account_id, created_at DESC);
CREATE INDEX ix_recipient_unread ON ntf_recipient (account_id) WHERE read_at IS NULL;

-- ---------- 待办 ----------
CREATE TABLE ntf_todo (
  id            VARCHAR(40) PRIMARY KEY,
  org_id        VARCHAR(32) NOT NULL,
  task_id       VARCHAR(64) NOT NULL,
  task_version  INT         NOT NULL,
  approval_id   VARCHAR(40) NOT NULL,
  biz_type      VARCHAR(48) NOT NULL,
  title         TEXT        NOT NULL,
  account_id    VARCHAR(32) NOT NULL,
  status        VARCHAR(12) NOT NULL CHECK (status IN ('OPEN', 'DONE', 'VOID')),
  done_by_me    BOOLEAN     NOT NULL DEFAULT FALSE,
  due_at        TIMESTAMPTZ,
  created_at    TIMESTAMPTZ NOT NULL,
  closed_at     TIMESTAMPTZ,
  UNIQUE (task_id, account_id)
);
CREATE INDEX ix_todo_open ON ntf_todo (account_id, created_at DESC) WHERE status = 'OPEN';
CREATE INDEX ix_todo_approval ON ntf_todo (approval_id);

-- 关闭事件先于创建事件到达时的标记，保留 7 天。键为任务 ID，或 'approval:' || 审批 ID（审批已结束）。
CREATE TABLE ntf_task_tombstone (
  task_id       VARCHAR(64) PRIMARY KEY,
  org_id        VARCHAR(32) NOT NULL,
  task_version  INT         NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL
);

-- ---------- 报告交付 ----------
CREATE TABLE ntf_report (
  report_id     VARCHAR(40) PRIMARY KEY,
  org_id        VARCHAR(32) NOT NULL,
  title         TEXT        NOT NULL,
  author_id     VARCHAR(32),
  require_ack   BOOLEAN     NOT NULL,
  published_at  TIMESTAMPTZ NOT NULL,
  revoked_at    TIMESTAMPTZ
);

CREATE TABLE ntf_delivery (
  id              VARCHAR(40) PRIMARY KEY,
  org_id          VARCHAR(32) NOT NULL,     -- 收件人所在组织
  report_id       VARCHAR(40) NOT NULL,
  report_org_id   VARCHAR(32) NOT NULL,     -- 报告所属组织
  grant_id        VARCHAR(40),              -- 跨组织交付时填写
  account_id      VARCHAR(32) NOT NULL,
  require_ack     BOOLEAN     NOT NULL,
  status          VARCHAR(16) NOT NULL CHECK (status IN ('DELIVERED', 'READ', 'ACKNOWLEDGED', 'REVOKED')),
  delivered_at    TIMESTAMPTZ NOT NULL,
  read_at         TIMESTAMPTZ,
  acked_at        TIMESTAMPTZ,
  UNIQUE (report_id, account_id),
  CHECK ((grant_id IS NULL) = (org_id = report_org_id))
);
CREATE INDEX ix_delivery_account ON ntf_delivery (account_id, delivered_at DESC);
CREATE INDEX ix_delivery_grant ON ntf_delivery (grant_id) WHERE grant_id IS NOT NULL;

CREATE TABLE ntf_cross_org_grant (
  id              VARCHAR(40) PRIMARY KEY,
  org_id          VARCHAR(32) NOT NULL,     -- 来源组织（授权的所有者）
  target_org_id   VARCHAR(32) NOT NULL,
  report_id       VARCHAR(40) NOT NULL,
  title           TEXT        NOT NULL,
  approval_id     VARCHAR(40) NOT NULL,
  status          VARCHAR(12) NOT NULL CHECK (status IN ('ACTIVE', 'EXPIRED', 'REVOKED')),
  expires_at      TIMESTAMPTZ NOT NULL,
  revoked_by      VARCHAR(40),
  revoked_reason  TEXT,
  created_at      TIMESTAMPTZ NOT NULL,
  UNIQUE (report_id, target_org_id, approval_id),
  CHECK (target_org_id NOT IN (org_id, 'PUBLIC', 'PLATFORM'))
);
CREATE INDEX ix_grant_target ON ntf_cross_org_grant (target_org_id, created_at DESC);

-- ---------- 偏好、模板、对账 ----------
CREATE TABLE ntf_preference (
  account_id     VARCHAR(32) PRIMARY KEY,
  org_id         VARCHAR(32) NOT NULL,
  locale         VARCHAR(8)  NOT NULL DEFAULT 'zh' CHECK (locale IN ('zh', 'en', 'ar')),
  muted          TEXT[]      NOT NULL DEFAULT '{}',
  quiet_hours    JSONB,
  updated_at     TIMESTAMPTZ NOT NULL
);

-- 系统管理员修改过的模板；没有记录的使用程序自带的默认模板。全平台共用，不按组织隔离。
CREATE TABLE ntf_template (
  category   VARCHAR(32) NOT NULL,
  locale     VARCHAR(8)  NOT NULL CHECK (locale IN ('zh', 'en', 'ar')),
  title      TEXT        NOT NULL,
  summary    TEXT,
  version    INT         NOT NULL,
  updated_by VARCHAR(40) NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (category, locale)
);

-- 对账结果只有数量，不含业务内容，不按组织隔离（系统管理员查看全部组织的结果）。
CREATE TABLE ntf_reconcile_run (
  id          VARCHAR(40) PRIMARY KEY,
  org_id      VARCHAR(32) NOT NULL,
  started_at  TIMESTAMPTZ NOT NULL,
  open_tasks  INT         NOT NULL,
  created     INT         NOT NULL,
  closed      INT         NOT NULL,
  error       TEXT
);
CREATE INDEX ix_reconcile_started ON ntf_reconcile_run (started_at DESC);

-- ---------- 行级安全 ----------
-- 与公共 SDK OrgRls.enableSql 生成的策略相同：读写都只限本组织（app.cross_org = on 时除外）。
CREATE FUNCTION pg_temp.ntf_org_rls(t text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
  EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
  EXECUTE format($p$CREATE POLICY %1$s_org_select ON %1$I FOR SELECT USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_insert ON %1$I FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_update ON %1$I FOR UPDATE USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true)) WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_delete ON %1$I FOR DELETE USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
END $$;

SELECT pg_temp.ntf_org_rls(t) FROM unnest(ARRAY['ntf_message', 'ntf_recipient', 'ntf_todo', 'ntf_task_tombstone',
                                              'ntf_report', 'ntf_preference']) AS t;

-- 全系统唯一允许两个组织读取同一条记录的地方（代码评审清单单列）：
-- 跨组织授权，来源组织和目标组织都能读；只有来源组织能写。
-- 交付记录，收件人组织和报告所属组织（查看回执）都能读；只有收件人组织能写。
SELECT pg_temp.ntf_org_rls(t) FROM unnest(ARRAY['ntf_cross_org_grant', 'ntf_delivery']) AS t;
DROP POLICY ntf_cross_org_grant_org_select ON ntf_cross_org_grant;
CREATE POLICY ntf_cross_org_grant_org_select ON ntf_cross_org_grant FOR SELECT USING (
  current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true)
  OR target_org_id = current_setting('app.org_id', true));
DROP POLICY ntf_delivery_org_select ON ntf_delivery;
CREATE POLICY ntf_delivery_org_select ON ntf_delivery FOR SELECT USING (
  current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true)
  OR report_org_id = current_setting('app.org_id', true));

-- ---------- 分区维护 ----------
-- 应用账号不能建表，通过这个函数（以所有者身份执行）创建未来几个月的分区、删除超过保留期的分区。
CREATE FUNCTION ntf_maintain_partitions(months_ahead int, keep_days int) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
  m date;
  t text;
  p record;
BEGIN
  FOR i IN -1..months_ahead LOOP
    m := date_trunc('month', now() + make_interval(months => i))::date;
    FOREACH t IN ARRAY ARRAY['ntf_message', 'ntf_recipient'] LOOP
      EXECUTE format('CREATE TABLE IF NOT EXISTS %I PARTITION OF %I FOR VALUES FROM (%L) TO (%L)',
                     t || '_' || to_char(m, 'YYYYMM'), t, m, (m + interval '1 month')::date);
    END LOOP;
  END LOOP;
  FOR p IN SELECT c.relname FROM pg_inherits i
             JOIN pg_class c ON c.oid = i.inhrelid
             JOIN pg_class pc ON pc.oid = i.inhparent
           WHERE pc.relname IN ('ntf_message', 'ntf_recipient') AND c.relname ~ '_[0-9]{6}$' LOOP
    IF to_date(right(p.relname, 6), 'YYYYMM') + interval '1 month' < now() - make_interval(days => keep_days) THEN
      EXECUTE format('DROP TABLE %I', p.relname);
    END IF;
  END LOOP;
END $$;
REVOKE ALL ON FUNCTION ntf_maintain_partitions(int, int) FROM PUBLIC;
SELECT ntf_maintain_partitions(2, 180);

-- ---------- 应用账号权限 ----------
GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON sdk_outbox, sdk_consumed_event, ntf_message, ntf_recipient, ntf_todo,
  ntf_task_tombstone, ntf_report, ntf_delivery, ntf_cross_org_grant, ntf_preference, ntf_template,
  ntf_reconcile_run TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE sdk_outbox_id_seq TO ${app_role};
GRANT EXECUTE ON FUNCTION ntf_maintain_partitions(int, int) TO ${app_role};
