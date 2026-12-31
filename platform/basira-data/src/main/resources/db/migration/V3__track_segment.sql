-- 保留的航迹段（待确认问题第 16、39 项）：原始航迹点在线保留 90 天，之后只保留被引用的航迹段。
-- 业务服务在航迹异常告警、图谱证据引用航迹时登记；保存时复制当时的点，航迹点分区删除后仍可查看。
CREATE TABLE da_track_segment (
  id          VARCHAR(40)  PRIMARY KEY,
  org_id      VARCHAR(32)  NOT NULL,
  track_key   VARCHAR(32)  NOT NULL,
  track_kind  VARCHAR(8)   NOT NULL CHECK (track_kind IN ('AIR', 'VESSEL')),
  from_ts     TIMESTAMPTZ  NOT NULL,
  to_ts       TIMESTAMPTZ  NOT NULL CHECK (to_ts > from_ts),
  points      JSONB        NOT NULL,
  point_count INT          NOT NULL,
  ref_type    VARCHAR(16)  NOT NULL CHECK (ref_type IN ('alert', 'evidence', 'report', 'assessment')),
  ref_id      VARCHAR(40)  NOT NULL,
  reason      TEXT,
  created_by  VARCHAR(40)  NOT NULL,
  created_at  TIMESTAMPTZ  NOT NULL,
  UNIQUE (org_id, ref_type, ref_id, track_key)
);
CREATE INDEX ix_track_segment_key ON da_track_segment (track_key, from_ts);

ALTER TABLE da_track_segment ENABLE ROW LEVEL SECURITY;
ALTER TABLE da_track_segment FORCE ROW LEVEL SECURITY;
CREATE POLICY da_track_segment_org_select ON da_track_segment FOR SELECT USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true) OR (org_id = 'PUBLIC' AND coalesce(current_setting('app.org_id', true), '') <> ''));
CREATE POLICY da_track_segment_org_insert ON da_track_segment FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT ON da_track_segment TO ${app_role};
