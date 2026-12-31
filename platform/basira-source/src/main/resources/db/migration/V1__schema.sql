-- 信源服务。设计见《信源服务详细设计》第 5 章。
-- 迁移以表所有者身份执行；应用账号 ${app_role} 只获得下面显式列出的表的权限（分区不授权，只能经父表访问）。
-- 信源配置、检查点、采集记录、采集区域是平台级配置，不按组织隔离；上传记录和内容指纹按组织隔离（行级安全）。

-- ---------- 公共 SDK 的表 ----------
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

-- ---------- 信源配置与运行状态 ----------
CREATE TABLE src_source (
  id                  VARCHAR(40)  PRIMARY KEY,
  type                VARCHAR(16)  NOT NULL CHECK (type IN ('news', 'osint', 'adsb', 'ais', 'gnss', 'reference', 'search')),
  adapter             VARCHAR(48)  NOT NULL,
  name                VARCHAR(128) NOT NULL,
  mode                VARCHAR(8)   NOT NULL CHECK (mode IN ('POLL', 'STREAM', 'BATCH')),
  config              JSONB        NOT NULL DEFAULT '{}',
  credential_ref      VARCHAR(128),
  egress_domains      TEXT[]       NOT NULL,
  schedule_seconds    INT          NOT NULL CHECK (schedule_seconds >= 5),
  rate_limit_per_min  INT          CHECK (rate_limit_per_min > 0),
  daily_call_limit    INT          CHECK (daily_call_limit > 0),
  default_reliability CHAR(1)      NOT NULL CHECK (default_reliability IN ('A', 'B', 'C', 'D', 'E', 'F')),
  status              VARCHAR(16)  NOT NULL DEFAULT 'UNKNOWN'
                      CHECK (status IN ('UNKNOWN', 'ONLINE', 'DELAYED', 'DEGRADED', 'OFFLINE', 'MAINTENANCE')),
  status_detail       JSONB        NOT NULL DEFAULT '{}',   -- 当前使用的来源、最近的错误等
  status_changed_at   TIMESTAMPTZ  NOT NULL,
  enabled             BOOLEAN      NOT NULL,
  -- 调度状态：多个实例共用，由持有租约的实例更新
  next_run_at         TIMESTAMPTZ  NOT NULL,
  consecutive_failures INT         NOT NULL DEFAULT 0,
  last_success_at     TIMESTAMPTZ,
  last_item_at        TIMESTAMPTZ,                         -- 最新条目的发布时间（数据新鲜度）
  version             INT          NOT NULL DEFAULT 1,
  created_at          TIMESTAMPTZ  NOT NULL,
  updated_at          TIMESTAMPTZ  NOT NULL,
  updated_by          VARCHAR(40)  NOT NULL,
  CHECK (enabled OR status = 'MAINTENANCE')
);

CREATE TABLE src_checkpoint (
  source_id   VARCHAR(40) NOT NULL REFERENCES src_source(id) ON DELETE CASCADE,
  scope       VARCHAR(64) NOT NULL DEFAULT '-',
  cursor      JSONB       NOT NULL,
  updated_at  TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (source_id, scope)
);

-- 采集区域：中心点 + 半径（不依赖 PostGIS：信源服务只需要中心点和半径）
CREATE TABLE src_collection_area (
  id          VARCHAR(40) PRIMARY KEY,
  name        VARCHAR(64) NOT NULL,
  center_lat  DOUBLE PRECISION NOT NULL CHECK (center_lat BETWEEN -90 AND 90),
  center_lng  DOUBLE PRECISION NOT NULL CHECK (center_lng BETWEEN -180 AND 180),
  radius_km   INT         NOT NULL CHECK (radius_km BETWEEN 1 AND 500),
  source_ids  VARCHAR(40)[] NOT NULL,
  enabled     BOOLEAN     NOT NULL,
  updated_at  TIMESTAMPTZ NOT NULL,
  updated_by  VARCHAR(40) NOT NULL
);

-- 按次计费信源的每日调用次数
CREATE TABLE src_source_usage (
  source_id       VARCHAR(40) NOT NULL REFERENCES src_source(id) ON DELETE CASCADE,
  day             DATE        NOT NULL,
  calls           INT         NOT NULL DEFAULT 0,
  limit_notified  BOOLEAN     NOT NULL DEFAULT FALSE,
  PRIMARY KEY (source_id, day)
);

-- 每轮采集记录：按月分区，保留 30 天
CREATE TABLE src_fetch_run (
  id           BIGSERIAL   NOT NULL,
  source_id    VARCHAR(40) NOT NULL,
  worker       VARCHAR(64) NOT NULL,
  started_at   TIMESTAMPTZ NOT NULL,
  finished_at  TIMESTAMPTZ,
  outcome      VARCHAR(12) NOT NULL CHECK (outcome IN ('SUCCESS', 'PARTIAL', 'FAILED', 'SKIPPED')),
  fetched      INT NOT NULL DEFAULT 0,
  new_items    INT NOT NULL DEFAULT 0,
  duplicates   INT NOT NULL DEFAULT 0,
  rejected     INT NOT NULL DEFAULT 0,
  http_status  INT,
  error        TEXT,
  PRIMARY KEY (id, started_at)
) PARTITION BY RANGE (started_at);
CREATE INDEX ix_fetch_run_source ON src_fetch_run (source_id, started_at DESC);

-- ---------- 按组织隔离 ----------
-- 文本内容指纹（保留 30 天）：完全重复用 content_hash；近似重复用 SimHash，
-- 64 位分成 4 段，汉明距离不超过 3 时至少有一段完全相同，按段查候选再精确比较。
CREATE TABLE src_fingerprint (
  org_id        VARCHAR(32) NOT NULL,
  content_hash  CHAR(64)    NOT NULL,
  simhash       BIGINT      NOT NULL,
  b0 INT NOT NULL, b1 INT NOT NULL, b2 INT NOT NULL, b3 INT NOT NULL,
  asset_id      VARCHAR(40) NOT NULL,
  source_id     VARCHAR(40),
  created_at    TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (org_id, content_hash)
);
CREATE INDEX ix_fp_b0 ON src_fingerprint (org_id, b0);
CREATE INDEX ix_fp_b1 ON src_fingerprint (org_id, b1);
CREATE INDEX ix_fp_b2 ON src_fingerprint (org_id, b2);
CREATE INDEX ix_fp_b3 ON src_fingerprint (org_id, b3);
CREATE INDEX ix_fp_created ON src_fingerprint (created_at);

CREATE TABLE src_upload (
  id               VARCHAR(40) PRIMARY KEY,
  org_id           VARCHAR(32) NOT NULL,
  asset_id         VARCHAR(40) NOT NULL,
  uploader_id      VARCHAR(32) NOT NULL,
  file_name        TEXT        NOT NULL,
  description      TEXT,
  category         VARCHAR(12) NOT NULL CHECK (category IN ('audio', 'document', 'image')),
  declared_type    VARCHAR(16) NOT NULL,              -- 扩展名
  detected_type    VARCHAR(64),                       -- 按文件头识别的类型
  size_bytes       BIGINT      NOT NULL,              -- 发起时声明的大小（用于配额）
  actual_bytes     BIGINT,
  duration_ms      BIGINT,
  classification   VARCHAR(16) NOT NULL,
  status           VARCHAR(16) NOT NULL CHECK (status IN ('UPLOADING', 'VALIDATING', 'ACCEPTED', 'REJECTED', 'EXPIRED')),
  reject_reason    VARCHAR(32),
  reject_detail    TEXT,
  created_at       TIMESTAMPTZ NOT NULL,
  expires_at       TIMESTAMPTZ NOT NULL,              -- 上传地址的有效期
  validating_since TIMESTAMPTZ,
  attempts         INT         NOT NULL DEFAULT 0,
  finished_at      TIMESTAMPTZ
);
CREATE INDEX ix_upload_org_day ON src_upload (org_id, created_at);
CREATE INDEX ix_upload_pending ON src_upload (status) WHERE status IN ('UPLOADING', 'VALIDATING');

-- 组织上传策略：每日上传总量、允许的最高密级（系统管理员维护；没有记录时用默认值）
CREATE TABLE src_upload_policy (
  org_id              VARCHAR(32) PRIMARY KEY,
  daily_bytes         BIGINT      NOT NULL CHECK (daily_bytes >= 0),
  max_classification  VARCHAR(16) NOT NULL,
  updated_at          TIMESTAMPTZ NOT NULL,
  updated_by          VARCHAR(40) NOT NULL
);

-- ---------- 行级安全（与公共 SDK OrgRls.enableSql 相同） ----------
CREATE FUNCTION pg_temp.src_org_rls(t text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
  EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
  EXECUTE format($p$CREATE POLICY %1$s_org_select ON %1$I FOR SELECT USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_insert ON %1$I FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_update ON %1$I FOR UPDATE USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true)) WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_delete ON %1$I FOR DELETE USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
END $$;
SELECT pg_temp.src_org_rls(t) FROM unnest(ARRAY['src_fingerprint', 'src_upload']) AS t;

-- ---------- 以所有者身份执行的维护函数 ----------
-- 应用账号不能建表、不能跨组织读写。以下函数只做固定的事，不接受任意 SQL。

-- 采集记录分区：创建未来几个月的分区，删除超过保留期的分区；同时删除过期的内容指纹。
CREATE FUNCTION src_maintain(months_ahead int, keep_days int, fingerprint_days int) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
  m date;
  r record;
BEGIN
  FOR i IN 0..months_ahead LOOP
    m := (date_trunc('month', now()) + make_interval(months => i))::date;
    EXECUTE format('CREATE TABLE IF NOT EXISTS %I PARTITION OF src_fetch_run FOR VALUES FROM (%L) TO (%L)',
                   'src_fetch_run_' || to_char(m, 'YYYYMM'), m, (m + interval '1 month')::date);
  END LOOP;
  FOR r IN SELECT c.relname, (regexp_match(c.relname, '_(\d{6})$'))[1] AS ym
           FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid JOIN pg_class p ON p.oid = i.inhparent
           WHERE p.relname = 'src_fetch_run' LOOP
    IF r.ym IS NOT NULL AND (to_date(r.ym, 'YYYYMM') + interval '1 month') < now() - make_interval(days => keep_days) THEN
      EXECUTE format('DROP TABLE %I', r.relname);
    END IF;
  END LOOP;
  DELETE FROM src_fingerprint WHERE created_at < now() - make_interval(days => fingerprint_days);
END $$;
REVOKE ALL ON FUNCTION src_maintain(int, int, int) FROM PUBLIC;
SELECT src_maintain(2, 30, 30);

-- 需要后台处理的上传（上传地址过期、校验中断）：只返回 ID 和组织，处理在各自组织的上下文中进行。
CREATE FUNCTION src_due_uploads(stuck_before timestamptz) RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT id, org_id FROM src_upload
  WHERE (status = 'UPLOADING' AND expires_at < now())
     OR (status = 'VALIDATING' AND validating_since < stuck_before)
  ORDER BY created_at LIMIT 200
$$;
REVOKE ALL ON FUNCTION src_due_uploads(timestamptz) FROM PUBLIC;

-- ---------- 应用账号权限 ----------
GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON sdk_outbox, sdk_consumed_event, src_source, src_checkpoint,
  src_collection_area, src_source_usage, src_fetch_run, src_fingerprint, src_upload, src_upload_policy TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE sdk_outbox_id_seq, src_fetch_run_id_seq TO ${app_role};
GRANT EXECUTE ON FUNCTION src_maintain(int, int, int), src_due_uploads(timestamptz) TO ${app_role};
