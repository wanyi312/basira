-- 模型引擎服务（Java 控制面）。设计见《模型引擎服务详细设计》第 7 章，实现差异见第 14 章。
-- 配置类表（提供方、提示词、流水线、能力设置、本体缓存）是平台级，不按组织隔离；
-- 作业、步骤、用量、配额、组织外部处理开关按组织隔离（行级安全）。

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

-- ---------- 配置（平台级） ----------
CREATE TABLE me_provider (
  id                  VARCHAR(40)  PRIMARY KEY,
  capability          VARCHAR(32)  NOT NULL,
  name                VARCHAR(64)  NOT NULL,
  kind                VARCHAR(8)   NOT NULL CHECK (kind IN ('HTTP', 'LOCAL', 'WORKER')),
  api_style           VARCHAR(16)  NOT NULL DEFAULT 'OPENAI' CHECK (api_style IN ('OPENAI', 'BUILTIN')),
  network             VARCHAR(8)   NOT NULL CHECK (network IN ('INTERNAL', 'EXTERNAL')),
  max_classification  VARCHAR(16)  NOT NULL,
  endpoint            TEXT,
  credential_ref      VARCHAR(128),
  model_name          VARCHAR(64)  NOT NULL,
  model_version       VARCHAR(32)  NOT NULL,
  model_family        VARCHAR(32),                 -- 提示词按模型系列选择（qwen、glm……）
  priority            INT          NOT NULL,
  weight              INT          NOT NULL DEFAULT 100 CHECK (weight > 0),
  rollout_percent     SMALLINT     NOT NULL DEFAULT 100 CHECK (rollout_percent BETWEEN 0 AND 100),
  timeout_base_ms     INT          NOT NULL CHECK (timeout_base_ms > 0),
  rtf                 REAL,
  concurrency         INT          NOT NULL CHECK (concurrency > 0),
  status              VARCHAR(12)  NOT NULL CHECK (status IN ('ACTIVE', 'CANARY', 'DISABLED')),
  version             INT          NOT NULL DEFAULT 1,
  updated_at          TIMESTAMPTZ  NOT NULL,
  updated_by          VARCHAR(48)  NOT NULL,
  CHECK (kind <> 'HTTP' OR endpoint IS NOT NULL)
);
CREATE INDEX ix_provider_capability ON me_provider (capability, priority);

-- 能力级设置：是否允许外部提供方处理公开数据（第一期默认开启）
CREATE TABLE me_capability_setting (
  capability               VARCHAR(32) PRIMARY KEY,
  external_public_allowed  BOOLEAN     NOT NULL,
  updated_at               TIMESTAMPTZ NOT NULL,
  updated_by               VARCHAR(48) NOT NULL
);

CREATE TABLE me_prompt (
  id             VARCHAR(40) PRIMARY KEY,
  capability     VARCHAR(32) NOT NULL,
  model_family   VARCHAR(32),                       -- 为空表示通用
  version        INT         NOT NULL,
  system_text    TEXT        NOT NULL,
  user_template  TEXT        NOT NULL,
  status         VARCHAR(12) NOT NULL CHECK (status IN ('DRAFT', 'PUBLISHED', 'RETIRED')),
  created_at     TIMESTAMPTZ NOT NULL,
  created_by     VARCHAR(48) NOT NULL
);
CREATE UNIQUE INDEX ux_prompt_version ON me_prompt (capability, coalesce(model_family, ''), version);

CREATE TABLE me_pipeline (
  id           VARCHAR(40) PRIMARY KEY,
  code         VARCHAR(48) NOT NULL,
  version      INT         NOT NULL,
  org_id       VARCHAR(32),                         -- 为空表示平台默认
  applies_to   VARCHAR(24)[] NOT NULL,              -- 适用的素材类型
  definition   JSONB       NOT NULL,
  status       VARCHAR(12) NOT NULL CHECK (status IN ('DRAFT', 'PUBLISHED', 'RETIRED')),
  created_at   TIMESTAMPTZ NOT NULL,
  created_by   VARCHAR(48) NOT NULL
);
CREATE UNIQUE INDEX ux_pipeline_version ON me_pipeline (code, version, coalesce(org_id, ''));

CREATE TABLE me_ontology (
  version     INT         PRIMARY KEY,
  body        JSONB       NOT NULL,
  fetched_at  TIMESTAMPTZ NOT NULL
);

-- ---------- 按组织隔离 ----------
CREATE TABLE me_quota (
  org_id          VARCHAR(32) NOT NULL,
  capability      VARCHAR(32) NOT NULL,
  max_concurrency INT         NOT NULL CHECK (max_concurrency > 0),
  daily_limit     BIGINT      NOT NULL CHECK (daily_limit >= 0),
  updated_at      TIMESTAMPTZ NOT NULL,
  updated_by      VARCHAR(48) NOT NULL,
  PRIMARY KEY (org_id, capability)
);

-- 配额用尽通知：每个组织、能力每天一次
CREATE TABLE me_quota_notice (
  org_id      VARCHAR(32) NOT NULL,
  capability  VARCHAR(32) NOT NULL,
  day         DATE        NOT NULL,
  PRIMARY KEY (org_id, capability, day)
);

CREATE TABLE me_job (
  id                 VARCHAR(40) PRIMARY KEY,
  org_id             VARCHAR(32) NOT NULL,
  asset_id           VARCHAR(40) NOT NULL,
  source_type        VARCHAR(24) NOT NULL,
  mime_type          VARCHAR(96),
  language           VARCHAR(8),
  duration_ms        BIGINT,
  classification     VARCHAR(16) NOT NULL,
  pipeline_code      VARCHAR(48) NOT NULL,
  pipeline_version   INT         NOT NULL,
  ontology_version   INT         NOT NULL,
  priority           SMALLINT    NOT NULL CHECK (priority BETWEEN 0 AND 3),
  status             VARCHAR(12) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'CANCELLED')),
  reason             VARCHAR(24) NOT NULL CHECK (reason IN ('INGEST', 'REPROCESS', 'MANUAL')),
  waiting_reason     VARCHAR(24),                   -- NO_PROVIDER（等待可用的提供方，如内网模型）| QUOTA
  error_code         VARCHAR(32),
  error_msg          TEXT,
  created_by         VARCHAR(48) NOT NULL,
  created_at         TIMESTAMPTZ NOT NULL,
  started_at         TIMESTAMPTZ,
  finished_at        TIMESTAMPTZ,
  version            INT         NOT NULL DEFAULT 1
);
CREATE INDEX ix_job_asset ON me_job (asset_id, created_at DESC);
-- 同一素材同一时间只有一个由入库触发的作业（重复的 data.asset.stored 不会重复处理）
CREATE UNIQUE INDEX ux_job_ingest ON me_job (asset_id) WHERE reason = 'INGEST';

CREATE TABLE me_job_step (
  job_id          VARCHAR(40) NOT NULL REFERENCES me_job(id),
  step_id         VARCHAR(32) NOT NULL,
  org_id          VARCHAR(32) NOT NULL,
  capability      VARCHAR(32) NOT NULL,
  depends_on      VARCHAR(32)[] NOT NULL,
  optional        BOOLEAN     NOT NULL,
  condition       TEXT,
  params          JSONB       NOT NULL DEFAULT '{}',
  -- WAITING：依赖未完成；PENDING：可执行；RUNNING；SUCCEEDED / FAILED / SKIPPED / CANCELLED
  status          VARCHAR(12) NOT NULL CHECK (status IN ('WAITING', 'PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'SKIPPED', 'CANCELLED')),
  priority        SMALLINT    NOT NULL,
  next_attempt_at TIMESTAMPTZ NOT NULL,
  lease_until     TIMESTAMPTZ,
  run_token       VARCHAR(40),                      -- 每次派发一个新值，迟到的结果按它丢弃
  provider_id     VARCHAR(40),
  model_name      VARCHAR(64),
  model_version   VARCHAR(32),
  prompt_version  INT,
  network         VARCHAR(8),
  failed_providers VARCHAR(40)[] NOT NULL DEFAULT '{}',
  attempts        INT         NOT NULL DEFAULT 0,
  output          JSONB,                            -- 中间结果，作业结束 7 天后清除
  metrics         JSONB       NOT NULL DEFAULT '{}', -- 结构校验丢弃的条数等
  error_code      VARCHAR(32),
  error_msg       TEXT,
  started_at      TIMESTAMPTZ,
  finished_at     TIMESTAMPTZ,
  PRIMARY KEY (job_id, step_id)
);
CREATE INDEX ix_step_due ON me_job_step (priority, next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ix_step_lease ON me_job_step (lease_until) WHERE status = 'RUNNING';

CREATE TABLE me_usage (
  id           BIGSERIAL   PRIMARY KEY,
  org_id       VARCHAR(32) NOT NULL,
  capability   VARCHAR(32) NOT NULL,
  provider_id  VARCHAR(40) NOT NULL,
  network      VARCHAR(8)  NOT NULL,
  job_id       VARCHAR(40),
  units        BIGINT      NOT NULL,
  duration_ms  INT         NOT NULL,
  outcome      VARCHAR(12) NOT NULL CHECK (outcome IN ('OK', 'ERROR', 'INVALID')),
  at           TIMESTAMPTZ NOT NULL
);
CREATE INDEX ix_usage_org_day ON me_usage (org_id, capability, at);

-- 组织外部处理开关（4.2）：组织管理员申请或关闭，安全管理员批准或拒绝
CREATE TABLE me_org_external (
  org_id        VARCHAR(32) PRIMARY KEY,
  status        VARCHAR(12) NOT NULL CHECK (status IN ('REQUESTED', 'APPROVED', 'REJECTED', 'DISABLED')),
  reason        TEXT        NOT NULL,
  requested_by  VARCHAR(48) NOT NULL,
  requested_at  TIMESTAMPTZ NOT NULL,
  decided_by    VARCHAR(48),
  decided_at    TIMESTAMPTZ,
  comment       TEXT,
  version       INT         NOT NULL DEFAULT 1
);
CREATE TABLE me_org_external_log (
  id        BIGSERIAL   PRIMARY KEY,
  org_id    VARCHAR(32) NOT NULL,
  action    VARCHAR(12) NOT NULL,
  actor     VARCHAR(48) NOT NULL,
  note      TEXT,
  at        TIMESTAMPTZ NOT NULL
);

-- ---------- 行级安全 ----------
CREATE FUNCTION pg_temp.me_org_rls(t text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
  EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
  EXECUTE format($p$CREATE POLICY %1$s_org_select ON %1$I FOR SELECT USING (org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_insert ON %1$I FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_update ON %1$I FOR UPDATE USING (org_id = current_setting('app.org_id', true)) WITH CHECK (org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_delete ON %1$I FOR DELETE USING (org_id = current_setting('app.org_id', true))$p$, t);
END $$;
SELECT pg_temp.me_org_rls(t) FROM unnest(ARRAY['me_quota', 'me_quota_notice', 'me_job', 'me_job_step', 'me_usage',
  'me_org_external', 'me_org_external_log']) AS t;

-- ---------- 受控的跨组织操作（SECURITY DEFINER，只返回调度所需的最少字段） ----------

-- 可执行的步骤：按优先级、时间排序
CREATE FUNCTION me_due_steps(now_ts timestamptz, max_rows int) RETURNS TABLE (job_id varchar, step_id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT s.job_id, s.step_id, s.org_id FROM me_job_step s
  WHERE s.status = 'PENDING' AND s.next_attempt_at <= now_ts
  ORDER BY s.priority, s.next_attempt_at LIMIT max_rows
$$;

-- 租约过期的步骤（执行实例失联）
CREATE FUNCTION me_stale_steps(now_ts timestamptz, max_rows int) RETURNS TABLE (job_id varchar, step_id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT s.job_id, s.step_id, s.org_id FROM me_job_step s
  WHERE s.status = 'RUNNING' AND s.lease_until < now_ts
  ORDER BY s.lease_until LIMIT max_rows
$$;

-- 已批准外部处理的组织（路由时判断；只返回组织 ID）
CREATE FUNCTION me_org_external_approved(org text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT EXISTS (SELECT 1 FROM me_org_external WHERE org_id = org AND status = 'APPROVED')
$$;

-- 安全管理员（平台）查看全部组织的申请
CREATE FUNCTION me_org_external_all() RETURNS SETOF me_org_external
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT * FROM me_org_external ORDER BY requested_at DESC
$$;

-- 平台管理：排队与执行中的步骤数（按能力汇总，不返回组织数据内容）
CREATE FUNCTION me_backlog() RETURNS TABLE (capability varchar, status varchar, steps bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT s.capability, s.status, count(*) FROM me_job_step s
  WHERE s.status IN ('PENDING', 'RUNNING') GROUP BY 1, 2 ORDER BY 1, 2
$$;

-- 平台管理：按组织统计用量（只返回汇总）
CREATE FUNCTION me_usage_summary(from_ts timestamptz, to_ts timestamptz)
  RETURNS TABLE (org_id varchar, capability varchar, provider_id varchar, network varchar, calls bigint, units bigint, errors bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT u.org_id, u.capability, u.provider_id, u.network, count(*), coalesce(sum(u.units), 0),
         count(*) FILTER (WHERE u.outcome <> 'OK')
  FROM me_usage u WHERE u.at >= from_ts AND u.at < to_ts
  GROUP BY u.org_id, u.capability, u.provider_id, u.network ORDER BY 1, 2, 3
$$;

-- 清理：作业结束 7 天后清除中间结果，用量保留 400 天
CREATE FUNCTION me_maintain(output_days int, usage_days int) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
BEGIN
  UPDATE me_job_step s SET output = NULL FROM me_job j
  WHERE s.job_id = j.id AND s.output IS NOT NULL AND j.status IN ('SUCCEEDED', 'PARTIAL', 'FAILED', 'CANCELLED')
    AND j.finished_at < now() - make_interval(days => output_days);
  DELETE FROM me_usage WHERE at < now() - make_interval(days => usage_days);
  DELETE FROM me_quota_notice WHERE day < current_date - 7;
END $$;

REVOKE ALL ON FUNCTION me_due_steps(timestamptz, int), me_stale_steps(timestamptz, int), me_org_external_approved(text),
  me_org_external_all(), me_usage_summary(timestamptz, timestamptz), me_backlog(), me_maintain(int, int) FROM PUBLIC;

-- ---------- 默认数据 ----------
-- 内置能力（本服务内完成，不经过模型）
INSERT INTO me_provider (id, capability, name, kind, api_style, network, max_classification, model_name, model_version,
  priority, timeout_base_ms, concurrency, status, updated_at, updated_by) VALUES
  ('BUILTIN-TEXT-LOAD', 'text.load', '读取文本素材', 'LOCAL', 'BUILTIN', 'INTERNAL', 'SECRET', 'builtin', '1', 0, 30000, 32, 'ACTIVE', now(), 'system'),
  ('BUILTIN-LANG', 'lang.detect', '按文字判断语种', 'LOCAL', 'BUILTIN', 'INTERNAL', 'SECRET', 'script-detect', '1', 0, 5000, 32, 'ACTIVE', now(), 'system'),
  ('BUILTIN-TEXT-EXTRACT', 'text.extract', '纯文本文档读取', 'LOCAL', 'BUILTIN', 'INTERNAL', 'SECRET', 'plain-text', '1', 0, 30000, 16, 'ACTIVE', now(), 'system'),
  ('BUILTIN-STORE', 'data.store', '写入机器层', 'LOCAL', 'BUILTIN', 'INTERNAL', 'SECRET', 'builtin', '1', 0, 60000, 16, 'ACTIVE', now(), 'system');

INSERT INTO me_capability_setting (capability, external_public_allowed, updated_at, updated_by) VALUES
  ('asr', true, now(), 'system'), ('translate', true, now(), 'system'), ('extract.entity', true, now(), 'system'),
  ('extract.relation', true, now(), 'system'), ('summarize', true, now(), 'system'), ('embed', true, now(), 'system');

INSERT INTO me_pipeline (id, code, version, org_id, applies_to, definition, status, created_at, created_by) VALUES
  ('PL-TEXT-NEWS-1', 'text.news', 1, NULL, ARRAY['news', 'search'], '{"steps": [
     {"id": "load", "capability": "text.load"},
     {"id": "lang", "capability": "lang.detect", "depends_on": ["load"]},
     {"id": "translate", "capability": "translate", "depends_on": ["lang"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["load"], "optional": true}]}', 'PUBLISHED', now(), 'system'),
  ('PL-TEXT-OSINT-1', 'text.osint', 1, NULL, ARRAY['osint'], '{"steps": [
     {"id": "load", "capability": "text.load"},
     {"id": "lang", "capability": "lang.detect", "depends_on": ["load"]},
     {"id": "translate", "capability": "translate", "depends_on": ["lang"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["load"], "optional": true}]}', 'PUBLISHED', now(), 'system'),
  ('PL-AUDIO-1', 'audio.default', 1, NULL, ARRAY['audio'], '{"steps": [
     {"id": "asr", "capability": "asr"},
     {"id": "translate", "capability": "translate", "depends_on": ["asr"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["asr"], "optional": true}]}', 'PUBLISHED', now(), 'system'),
  ('PL-DOCUMENT-1', 'document.default', 1, NULL, ARRAY['document'], '{"steps": [
     {"id": "extract", "capability": "text.extract"},
     {"id": "lang", "capability": "lang.detect", "depends_on": ["extract"]},
     {"id": "translate", "capability": "translate", "depends_on": ["lang"]},
     {"id": "entity", "capability": "extract.entity", "depends_on": ["translate"]},
     {"id": "relation", "capability": "extract.relation", "depends_on": ["entity"]},
     {"id": "embed", "capability": "embed", "depends_on": ["extract"], "optional": true}]}', 'PUBLISHED', now(), 'system');

-- ---------- 授权 ----------
GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON sdk_outbox, sdk_consumed_event, me_provider, me_capability_setting, me_prompt,
  me_pipeline, me_ontology, me_quota, me_quota_notice, me_job, me_job_step, me_usage, me_org_external TO ${app_role};
GRANT SELECT, INSERT ON me_org_external_log TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE sdk_outbox_id_seq, me_usage_id_seq, me_org_external_log_id_seq TO ${app_role};
GRANT EXECUTE ON FUNCTION me_due_steps(timestamptz, int), me_stale_steps(timestamptz, int), me_org_external_approved(text),
  me_org_external_all(), me_usage_summary(timestamptz, timestamptz), me_backlog(), me_maintain(int, int) TO ${app_role};
