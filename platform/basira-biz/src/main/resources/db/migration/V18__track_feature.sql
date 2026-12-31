-- 航迹特征（doc/航迹参与交叉印证设计.md 3.3）：航迹规则 worker 逐点检测，同一特征连续出现时延长时间段。
-- 航迹是公共数据，特征不分组织（与 biz_track_last 相同）。保留 30 天。
CREATE TABLE biz_track_feature (
  id          BIGSERIAL    PRIMARY KEY,
  track_key   VARCHAR(32)  NOT NULL,
  track_kind  VARCHAR(8)   NOT NULL,
  feature     VARCHAR(32)  NOT NULL,
  from_ts     TIMESTAMPTZ  NOT NULL,
  to_ts       TIMESTAMPTZ  NOT NULL,
  points      INT          NOT NULL DEFAULT 1,
  detail      JSONB,
  CHECK (to_ts >= from_ts)
);
CREATE INDEX ix_track_feature_key ON biz_track_feature (track_key, feature, to_ts DESC);
CREATE INDEX ix_track_feature_time ON biz_track_feature (to_ts);
GRANT SELECT, INSERT, UPDATE, DELETE ON biz_track_feature TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE biz_track_feature_id_seq TO ${app_role};

-- 绕圈检测的状态：从 turn_since 起累计的转向角（有符号，度）和起点位置
ALTER TABLE biz_track_last ADD COLUMN turn_deg DOUBLE PRECISION, ADD COLUMN turn_since TIMESTAMPTZ,
  ADD COLUMN turn_lat DOUBLE PRECISION, ADD COLUMN turn_lng DOUBLE PRECISION;
