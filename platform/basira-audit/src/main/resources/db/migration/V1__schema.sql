-- 审计服务。设计见《审计服务详细设计》第 3 章，实现差异见第 12 章。
-- 审计表不开启行级安全：查看范围由服务按调用人身份追加条件（第 4 章）。
-- 应用账号对审计记录只有 INSERT、SELECT；触发器拒绝任何账号（含表所有者）的 UPDATE、DELETE。

-- ---------- 公共 SDK 的表（审计服务自身的事件、对审计数据的查看与导出记录） ----------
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

-- ---------- 审计记录（按月分区，只追加） ----------
CREATE TABLE au_record (
  chain_id            SMALLINT     NOT NULL,
  seq                 BIGINT       NOT NULL,
  audit_id            VARCHAR(40)  NOT NULL,
  occurred_at         TIMESTAMPTZ  NOT NULL,
  received_at         TIMESTAMPTZ  NOT NULL,
  service             VARCHAR(48)  NOT NULL,
  producer_instance   VARCHAR(96)  NOT NULL,
  producer_seq        BIGINT       NOT NULL,
  trace_id            VARCHAR(64),
  actor_type          VARCHAR(8)   NOT NULL,
  actor_id            VARCHAR(48)  NOT NULL,
  actor_org_id        VARCHAR(32),
  actor_roles         TEXT[]       NOT NULL,
  actor_admin_type    VARCHAR(16),
  client_ip           VARCHAR(64),                  -- 原样保存（不用 INET，避免格式归一影响哈希）
  user_agent          VARCHAR(256),
  delegation_grant_id VARCHAR(40),
  org_id              VARCHAR(32)  NOT NULL,
  action              VARCHAR(96)  NOT NULL,
  object_type         VARCHAR(32),
  object_id           VARCHAR(96),
  outcome             VARCHAR(8)   NOT NULL CHECK (outcome IN ('SUCCESS', 'FAILURE', 'DENIED')),
  level               VARCHAR(12)  NOT NULL CHECK (level IN ('NORMAL', 'SENSITIVE', 'SECURITY')),
  reason              TEXT,
  changes             TEXT,                         -- 规范化 JSON 文本（参与哈希，原样保存）
  prev_hash           CHAR(64)     NOT NULL,
  hash                CHAR(64)     NOT NULL,
  PRIMARY KEY (chain_id, seq, occurred_at)
) PARTITION BY RANGE (occurred_at);

-- 时间落在已建分区之外的记录（如发送方时钟异常）进入默认分区，不丢弃
CREATE TABLE au_record_default PARTITION OF au_record DEFAULT;

CREATE UNIQUE INDEX uk_au_audit_id ON au_record (audit_id, occurred_at);
CREATE INDEX ix_au_audit_id ON au_record (audit_id);
CREATE INDEX ix_au_time    ON au_record USING BRIN (occurred_at);
CREATE INDEX ix_au_actor   ON au_record (actor_id, occurred_at DESC);
CREATE INDEX ix_au_org     ON au_record (org_id, occurred_at DESC);
CREATE INDEX ix_au_actorg  ON au_record (actor_org_id, occurred_at DESC);
CREATE INDEX ix_au_obj     ON au_record (object_type, object_id);
CREATE INDEX ix_au_act     ON au_record (action, occurred_at DESC);
CREATE INDEX ix_au_trace   ON au_record (trace_id);
CREATE INDEX ix_au_ip      ON au_record (client_ip, occurred_at DESC);
CREATE INDEX ix_au_chain   ON au_record (chain_id, seq);
CREATE INDEX ix_au_recv    ON au_record (chain_id, received_at);
CREATE INDEX ix_au_prod    ON au_record (producer_instance, producer_seq);

CREATE FUNCTION au_reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'audit records are append-only (% rejected)', TG_OP USING ERRCODE = 'insufficient_privilege';
END $$;
CREATE TRIGGER au_record_append_only BEFORE UPDATE OR DELETE ON au_record
  FOR EACH ROW EXECUTE FUNCTION au_reject_change();
CREATE TRIGGER au_record_no_truncate BEFORE TRUNCATE ON au_record
  FOR EACH STATEMENT EXECUTE FUNCTION au_reject_change();

-- 每条链的末端（写入时加锁，保证同一条链串行写入）
CREATE TABLE au_chain_head (
  chain_id  SMALLINT    PRIMARY KEY,
  seq       BIGINT      NOT NULL,
  hash      CHAR(64)    NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL
);

-- 每个发送实例收到的最大序号
CREATE TABLE au_producer (
  producer_instance VARCHAR(96) PRIMARY KEY,
  service           VARCHAR(48) NOT NULL,
  max_seq           BIGINT      NOT NULL,
  first_seen        TIMESTAMPTZ NOT NULL,
  last_seen         TIMESTAMPTZ NOT NULL
);

-- 序号断档：[expected_seq, received_seq) 之间的事件尚未收到
CREATE TABLE au_gap (
  producer_instance VARCHAR(96) NOT NULL,
  expected_seq      BIGINT      NOT NULL,
  received_seq      BIGINT      NOT NULL,
  detected_at       TIMESTAMPTZ NOT NULL,
  resolved_at       TIMESTAMPTZ,
  alerted_at        TIMESTAMPTZ,
  PRIMARY KEY (producer_instance, expected_seq)
);

CREATE TABLE au_malformed (
  id           BIGSERIAL   PRIMARY KEY,
  received_at  TIMESTAMPTZ NOT NULL,
  chain_id     SMALLINT,
  raw          BYTEA       NOT NULL,
  error        TEXT        NOT NULL
);

CREATE TABLE au_anchor (
  day          DATE        PRIMARY KEY,
  chain_heads  JSONB       NOT NULL,
  payload      TEXT        NOT NULL,              -- 被签名的规范化 JSON
  signature    TEXT        NOT NULL,
  key_id       VARCHAR(32) NOT NULL,
  stored_key   TEXT,                              -- 对象锁定桶中的副本
  created_at   TIMESTAMPTZ NOT NULL
);

CREATE TABLE au_verification (
  id           BIGSERIAL   PRIMARY KEY,
  scope_from   TIMESTAMPTZ NOT NULL,
  scope_to     TIMESTAMPTZ NOT NULL,
  triggered_by VARCHAR(48) NOT NULL,
  result       VARCHAR(8)  NOT NULL CHECK (result IN ('PASS', 'FAIL')),
  detail       JSONB,
  finished_at  TIMESTAMPTZ NOT NULL
);

-- 告警规则的阈值（安全管理员可调整）
CREATE TABLE au_rule_setting (
  rule_code       VARCHAR(48) PRIMARY KEY,
  enabled         BOOLEAN     NOT NULL,
  threshold       INT,
  window_minutes  INT,
  updated_at      TIMESTAMPTZ NOT NULL,
  updated_by      VARCHAR(48) NOT NULL
);
INSERT INTO au_rule_setting (rule_code, enabled, threshold, window_minutes, updated_at, updated_by) VALUES
  ('SEC-LOGIN-FAIL', true, 5, 10, now(), 'system'),
  ('SEC-LOGIN-SPRAY', true, 10, 10, now(), 'system'),
  ('SEC-ADMIN-NEW-IP', true, NULL, NULL, now(), 'system'),
  ('SEC-OFF-HOURS', true, NULL, NULL, now(), 'system'),
  ('SEC-BULK-EXPORT', true, 5, 1440, now(), 'system'),
  ('SEC-DENIED-BURST', true, 20, 10, now(), 'system'),
  ('SEC-DELEGATION', true, NULL, NULL, now(), 'system'),
  ('SEC-CROSS-ORG', true, NULL, NULL, now(), 'system'),
  ('SEC-AUDIT-GAP', true, NULL, 5, now(), 'system'),
  ('SEC-AUDIT-CHAIN', true, NULL, NULL, now(), 'system'),
  ('SEC-AUDIT-STORAGE', true, 80, NULL, now(), 'system'),
  ('SEC-AUDIT-MALFORMED', true, NULL, 60, now(), 'system');

-- 管理员账号与用过的 IP（SEC-ADMIN-NEW-IP）
CREATE TABLE au_admin_actor (
  actor_id    VARCHAR(48) PRIMARY KEY,
  admin_type  VARCHAR(16) NOT NULL,
  first_seen  TIMESTAMPTZ NOT NULL
);
CREATE TABLE au_actor_ip (
  actor_id    VARCHAR(48) NOT NULL,
  client_ip   VARCHAR(64) NOT NULL,
  first_seen  TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (actor_id, client_ip)
);

CREATE TABLE au_security_alert (
  id           VARCHAR(40)   PRIMARY KEY,
  rule_code    VARCHAR(48)   NOT NULL,
  severity     VARCHAR(12)   NOT NULL CHECK (severity IN ('info', 'medium', 'high', 'critical')),
  subject      JSONB         NOT NULL,
  subject_key  VARCHAR(160)  NOT NULL,             -- 同一规则、同一对象在窗口内只告警一次
  record_ids   VARCHAR(40)[] NOT NULL,
  status       VARCHAR(16)   NOT NULL CHECK (status IN ('OPEN', 'ACKNOWLEDGED', 'CLOSED')),
  handled_by   VARCHAR(48),
  note         TEXT,
  created_at   TIMESTAMPTZ   NOT NULL,
  updated_at   TIMESTAMPTZ   NOT NULL,
  version      INT           NOT NULL DEFAULT 1
);
CREATE INDEX ix_alert_rule ON au_security_alert (rule_code, subject_key, created_at DESC);
CREATE INDEX ix_alert_status ON au_security_alert (status, created_at DESC);

-- 导出任务（统一任务模型：QUEUED → RUNNING → SUCCEEDED / FAILED）
CREATE TABLE au_export (
  id            VARCHAR(40)  PRIMARY KEY,
  requested_by  VARCHAR(48)  NOT NULL,
  requester_org VARCHAR(32)  NOT NULL,
  scope         JSONB        NOT NULL,              -- 查看范围（按请求人身份确定）
  criteria      JSONB        NOT NULL,
  format        VARCHAR(8)   NOT NULL CHECK (format IN ('JSONL', 'CSV')),
  status        VARCHAR(12)  NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
  rows          BIGINT,
  file_key      TEXT,
  file_sha256   CHAR(64),
  manifest_key  TEXT,
  error         TEXT,
  attempts      INT          NOT NULL DEFAULT 0,
  created_at    TIMESTAMPTZ  NOT NULL,
  started_at    TIMESTAMPTZ,
  finished_at   TIMESTAMPTZ,
  expires_at    TIMESTAMPTZ
);
CREATE INDEX ix_export_status ON au_export (status, created_at);

-- ---------- 分区维护（表所有者执行） ----------
CREATE FUNCTION au_ensure_partitions(months_ahead int) RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
  m date := date_trunc('month', now() - interval '1 month')::date;
  created int := 0;
  name text;
BEGIN
  IF months_ahead < 0 OR months_ahead > 24 THEN
    RAISE EXCEPTION 'months_ahead out of range';
  END IF;
  WHILE m <= (date_trunc('month', now()) + make_interval(months => months_ahead))::date LOOP
    name := 'au_record_' || to_char(m, 'YYYYMM');
    IF NOT EXISTS (SELECT 1 FROM pg_class WHERE relname = name) THEN
      -- 默认分区里已有该月的记录时不能直接建分区：跳过，由运维迁移（极少发生）
      IF NOT EXISTS (SELECT 1 FROM au_record_default WHERE occurred_at >= m AND occurred_at < (m + interval '1 month')) THEN
        EXECUTE format('CREATE TABLE %I PARTITION OF au_record FOR VALUES FROM (%L) TO (%L)', name, m, (m + interval '1 month')::date);
        created := created + 1;
      END IF;
    END IF;
    m := (m + interval '1 month')::date;
  END LOOP;
  RETURN created;
END $$;

CREATE FUNCTION au_storage_bytes() RETURNS bigint
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT pg_database_size(current_database())
$$;

REVOKE ALL ON FUNCTION au_ensure_partitions(int), au_storage_bytes() FROM PUBLIC;

SELECT au_ensure_partitions(3);

-- ---------- 授权 ----------
GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT ON au_record, au_malformed, au_anchor, au_verification, au_admin_actor, au_actor_ip TO ${app_role};
GRANT SELECT, INSERT, UPDATE ON au_chain_head, au_producer, au_gap, au_rule_setting, au_security_alert, au_export TO ${app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON sdk_outbox, sdk_consumed_event TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE sdk_outbox_id_seq, au_malformed_id_seq, au_verification_id_seq TO ${app_role};
GRANT EXECUTE ON FUNCTION au_ensure_partitions(int), au_storage_bytes() TO ${app_role};
