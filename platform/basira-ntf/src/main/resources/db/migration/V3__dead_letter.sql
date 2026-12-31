-- 死信（2026-12-17）：本服务消费失败、重试用尽后转入 <主题>-dlt 的消息。死信主题由订阅同一主题的各服务共用，
-- 每个服务只收集原消费组属于自己的那些（消息头 kafka_dlt-original-consumer-group），在管理台查看、重放或丢弃。
CREATE TABLE sdk_dead_letter (
  id                  BIGSERIAL    PRIMARY KEY,
  dlt_topic           VARCHAR(160) NOT NULL,
  dlt_partition       INT          NOT NULL,
  dlt_offset          BIGINT       NOT NULL,
  original_topic      VARCHAR(128) NOT NULL,
  original_partition  INT,
  original_offset     BIGINT,
  consumer_group      VARCHAR(128) NOT NULL,
  msg_key             VARCHAR(256),
  headers             JSONB        NOT NULL,          -- 原消息头（文本），不含 kafka_dlt-*
  payload             TEXT,
  exception_class     VARCHAR(256),
  exception_message   TEXT,
  stacktrace          TEXT,
  failed_at           TIMESTAMPTZ  NOT NULL,
  status              VARCHAR(16)  NOT NULL DEFAULT 'NEW',   -- NEW | REPLAYING | REPLAYED | DISCARDED
  replay_attempts     INT          NOT NULL DEFAULT 0,
  last_replay_error   TEXT,
  handled_by          VARCHAR(32),
  handled_at          TIMESTAMPTZ,
  note                TEXT,
  UNIQUE (dlt_topic, dlt_partition, dlt_offset)
);
CREATE INDEX ix_dead_letter_status ON sdk_dead_letter (status, id DESC);

GRANT SELECT, INSERT, UPDATE, DELETE ON sdk_dead_letter TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE sdk_dead_letter_id_seq TO ${app_role};
