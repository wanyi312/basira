-- 容量控制（《模型引擎服务详细设计》4.5，2026-12-21）：单个提供方的并发上限（多实例共享计数，给页面调用预留份额）、
-- 云服务限流后的退让、每分钟请求数和令牌数上限、按用途选模型、管理台录入的加密凭据、排队积压提醒。

-- 用途：ALL 两者都可；PIPELINE 只用于批量处理（作业步骤、知识库向量化）；INTERACTIVE 只用于页面上的同步调用和问答
ALTER TABLE me_provider ADD COLUMN usage VARCHAR(12) NOT NULL DEFAULT 'ALL'
  CHECK (usage IN ('ALL', 'PIPELINE', 'INTERACTIVE'));
-- 每分钟请求数、令牌数上限（与云服务给 Key 的限额对齐）；为空表示不限
ALTER TABLE me_provider ADD COLUMN rpm_limit INT CHECK (rpm_limit > 0);
ALTER TABLE me_provider ADD COLUMN tpm_limit BIGINT CHECK (tpm_limit > 0);

-- 正在执行的调用（占用的并发名额）。作业步骤的名额令牌就是步骤的执行令牌；过期的名额视为已释放（实例失联）
CREATE TABLE me_provider_slot (
  token        VARCHAR(40) PRIMARY KEY,
  provider_id  VARCHAR(40) NOT NULL,
  org_id       VARCHAR(32) NOT NULL,
  capability   VARCHAR(32) NOT NULL,
  usage        VARCHAR(12) NOT NULL CHECK (usage IN ('PIPELINE', 'INTERACTIVE')),
  acquired_at  TIMESTAMPTZ NOT NULL,
  expires_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX ix_slot_provider ON me_provider_slot (provider_id, expires_at);
CREATE INDEX ix_slot_org ON me_provider_slot (org_id, capability, expires_at);

-- 运行状态：被限流后的冷却截止时间与临时下调的并发（为空表示按配置值），逐步恢复
CREATE TABLE me_provider_runtime (
  provider_id            VARCHAR(40) PRIMARY KEY,
  effective_concurrency  INT CHECK (effective_concurrency > 0),
  cooldown_until         TIMESTAMPTZ,
  throttled_total        BIGINT      NOT NULL DEFAULT 0,
  last_throttled_at      TIMESTAMPTZ,
  last_raise_at          TIMESTAMPTZ
);

-- 每分钟的请求数、令牌数（按分钟起点）；保留 1 天
CREATE TABLE me_provider_minute (
  provider_id  VARCHAR(40) NOT NULL,
  minute       TIMESTAMPTZ NOT NULL,
  requests     INT         NOT NULL,
  tokens       BIGINT      NOT NULL,
  PRIMARY KEY (provider_id, minute)
);

-- 步骤因所有模型都满而开始等待的时间（领取后清空）；可选步骤等待过久时跳过
ALTER TABLE me_job_step ADD COLUMN busy_since TIMESTAMPTZ;
CREATE INDEX ix_step_busy ON me_job_step (capability, busy_since) WHERE status = 'PENDING' AND busy_since IS NOT NULL;

-- 被限流的调用单独计数
ALTER TABLE me_usage DROP CONSTRAINT me_usage_outcome_check;
ALTER TABLE me_usage ADD CONSTRAINT me_usage_outcome_check CHECK (outcome IN ('OK', 'ERROR', 'INVALID', 'THROTTLED'));

-- 管理台录入的凭据（API Key）：AES-256-GCM 加密，密钥来自 MODEL_CREDENTIAL_KEY；只能写入、不能读出
CREATE TABLE me_credential (
  name         VARCHAR(128) PRIMARY KEY,
  ciphertext   BYTEA        NOT NULL,
  fingerprint  VARCHAR(16)  NOT NULL,   -- SHA-256 前 8 字节（十六进制），用于核对是不是同一个 Key
  created_at   TIMESTAMPTZ  NOT NULL,
  created_by   VARCHAR(48)  NOT NULL,
  updated_at   TIMESTAMPTZ  NOT NULL,
  updated_by   VARCHAR(48)  NOT NULL
);

-- 积压提醒：每个能力每小时只发一次（多实例去重）
CREATE TABLE me_capacity_notice (
  capability  VARCHAR(32) NOT NULL,
  hour        TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (capability, hour)
);

-- 按能力统计因模型繁忙而等待的步骤、最早开始等待的时间、24 小时内因繁忙跳过的可选步骤（跨组织，只返回汇总）
CREATE FUNCTION me_capacity_backlog(since_ts timestamptz)
  RETURNS TABLE (capability varchar, waiting bigint, oldest timestamptz, skipped bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  WITH w AS (
    SELECT s.capability, count(*) AS waiting, min(s.busy_since) AS oldest FROM me_job_step s
    WHERE s.status = 'PENDING' AND s.busy_since IS NOT NULL GROUP BY 1
  ), k AS (
    SELECT s.capability, count(*) AS skipped FROM me_job_step s
    WHERE s.status = 'SKIPPED' AND s.finished_at >= since_ts AND s.output ->> 'skipped' = 'BUSY' GROUP BY 1
  )
  SELECT coalesce(w.capability, k.capability), coalesce(w.waiting, 0), w.oldest, coalesce(k.skipped, 0)
  FROM w FULL JOIN k ON k.capability = w.capability ORDER BY 1
$$;

-- 按提供方统计被限流的调用次数（跨组织，只返回汇总）
CREATE FUNCTION me_provider_throttled(since_ts timestamptz) RETURNS TABLE (provider_id varchar, throttled bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT u.provider_id, count(*) FROM me_usage u WHERE u.outcome = 'THROTTLED' AND u.at >= since_ts GROUP BY 1
$$;

-- 清理：增加过期的名额、每分钟计数、积压提醒记录
CREATE OR REPLACE FUNCTION me_maintain(output_days int, usage_days int) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
BEGIN
  UPDATE me_job_step s SET output = NULL FROM me_job j
  WHERE s.job_id = j.id AND s.output IS NOT NULL AND j.status IN ('SUCCEEDED', 'PARTIAL', 'FAILED', 'CANCELLED')
    AND j.finished_at < now() - make_interval(days => output_days);
  DELETE FROM me_usage WHERE at < now() - make_interval(days => usage_days);
  DELETE FROM me_quota_notice WHERE day < current_date - 7;
  DELETE FROM me_provider_slot WHERE expires_at < now() - interval '1 hour';
  DELETE FROM me_provider_minute WHERE minute < now() - interval '1 day';
  DELETE FROM me_capacity_notice WHERE hour < now() - interval '2 days';
END $$;

REVOKE ALL ON FUNCTION me_capacity_backlog(timestamptz), me_provider_throttled(timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION me_capacity_backlog(timestamptz), me_provider_throttled(timestamptz) TO ${app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON me_provider_slot, me_provider_runtime, me_provider_minute, me_credential,
  me_capacity_notice TO ${app_role};
