-- 外部工作节点（第 14 章）：记录最近一次心跳的工作节点
ALTER TABLE me_job_step ADD COLUMN worker_id VARCHAR(64);

-- 模型评测（第 12 章）：评测集（输入 + 参考答案）、对某个提供方的一次评测、逐条结果。只有平台系统管理员使用。
CREATE TABLE me_eval_set (
  id              VARCHAR(40)  PRIMARY KEY,
  capability      VARCHAR(32)  NOT NULL CHECK (capability IN ('translate', 'summarize', 'extract.entity', 'asr')),
  name            VARCHAR(100) NOT NULL,
  description     VARCHAR(500),
  classification  VARCHAR(16)  NOT NULL,
  params          JSONB        NOT NULL DEFAULT '{}',
  items           INT          NOT NULL,
  baseline_run_id VARCHAR(40),
  created_by      VARCHAR(48)  NOT NULL,
  created_at      TIMESTAMPTZ  NOT NULL,
  version         INT          NOT NULL DEFAULT 1
);

CREATE TABLE me_eval_item (
  set_id     VARCHAR(40) NOT NULL REFERENCES me_eval_set(id) ON DELETE CASCADE,
  ord        INT         NOT NULL,
  input      JSONB       NOT NULL,
  reference  JSONB       NOT NULL,
  PRIMARY KEY (set_id, ord)
);

CREATE TABLE me_eval_run (
  id           VARCHAR(40)  PRIMARY KEY,
  set_id       VARCHAR(40)  NOT NULL REFERENCES me_eval_set(id) ON DELETE CASCADE,
  provider_id  VARCHAR(40)  NOT NULL,
  model_name   VARCHAR(64)  NOT NULL,
  model_version VARCHAR(32) NOT NULL,
  prompt_version INT,
  status       VARCHAR(12)  NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
  done         INT          NOT NULL DEFAULT 0,
  errors       INT          NOT NULL DEFAULT 0,
  metrics      JSONB,
  error        VARCHAR(500),
  created_by   VARCHAR(48)  NOT NULL,
  started_at   TIMESTAMPTZ  NOT NULL,
  finished_at  TIMESTAMPTZ
);
CREATE INDEX ix_eval_run_set ON me_eval_run (set_id, started_at DESC);

CREATE TABLE me_eval_result (
  run_id      VARCHAR(40) NOT NULL REFERENCES me_eval_run(id) ON DELETE CASCADE,
  ord         INT         NOT NULL,
  output      JSONB,
  score       JSONB,
  latency_ms  INT,
  error       VARCHAR(300),
  PRIMARY KEY (run_id, ord)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON me_eval_set, me_eval_item, me_eval_run, me_eval_result TO ${app_role};
