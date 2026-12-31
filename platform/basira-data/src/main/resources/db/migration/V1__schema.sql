-- 数据/知识服务。设计见《数据知识服务详细设计》第 3 章，实现差异见第 10 章。
-- 迁移以表所有者身份执行；应用账号 ${app_role} 只获得下面显式列出的表的权限（分区不授权，只能经父表访问）。
-- 业务数据全部按组织隔离（行级安全）：读本组织和 PUBLIC，写只能写本组织。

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

-- ---------- 原始层 ----------
CREATE TABLE da_asset (
  id                 VARCHAR(40)  PRIMARY KEY,
  org_id             VARCHAR(32)  NOT NULL,
  source_type        VARCHAR(24)  NOT NULL,
  source_id          VARCHAR(40),
  source_ref         TEXT,
  title              TEXT,
  language           VARCHAR(8),
  captured_at        TIMESTAMPTZ  NOT NULL,
  ingested_at        TIMESTAMPTZ  NOT NULL,
  content_hash       CHAR(64),                    -- 用户上传在完成时计算，此前为空
  blob_key           TEXT         NOT NULL,
  mime_type          VARCHAR(96),
  size_bytes         BIGINT,
  duration_ms        BIGINT,
  classification     VARCHAR(16)  NOT NULL,
  lat                DOUBLE PRECISION CHECK (lat BETWEEN -90 AND 90),
  lng                DOUBLE PRECISION CHECK (lng BETWEEN -180 AND 180),
  status             VARCHAR(16)  NOT NULL
                     CHECK (status IN ('UPLOADING', 'STORED', 'PROCESSING', 'PROCESSED', 'FAILED', 'ARCHIVED',
                                       'REJECTED', 'EXPIRED', 'DUPLICATE')),
  status_reason      TEXT,
  duplicate_of       VARCHAR(40),
  upload_expires_at  TIMESTAMPTZ,
  stored_at          TIMESTAMPTZ,
  metadata           JSONB        NOT NULL DEFAULT '{}',
  version            INT          NOT NULL DEFAULT 1,
  updated_at         TIMESTAMPTZ  NOT NULL,
  UNIQUE (id, org_id),                            -- 供证据表的组合外键使用
  CHECK ((lat IS NULL) = (lng IS NULL))
);
-- 去重只约束有效素材：被拒收、过期、判定重复的不占用指纹
CREATE UNIQUE INDEX ux_asset_hash ON da_asset (org_id, content_hash)
  WHERE content_hash IS NOT NULL AND status NOT IN ('REJECTED', 'EXPIRED', 'DUPLICATE');
CREATE INDEX ix_asset_org_time ON da_asset (org_id, captured_at DESC);
CREATE INDEX ix_asset_uploading ON da_asset (upload_expires_at) WHERE status = 'UPLOADING';

-- 航迹点：按天分区（分区由 da_ensure_track_partitions 创建）
CREATE TABLE da_track_point (
  org_id       VARCHAR(32)  NOT NULL,
  track_key    VARCHAR(32)  NOT NULL,
  track_kind   VARCHAR(8)   NOT NULL CHECK (track_kind IN ('AIR', 'VESSEL')),
  ts           TIMESTAMPTZ  NOT NULL,
  lat          DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
  lng          DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
  altitude_ft  INT,
  speed_kt     REAL,
  heading_deg  REAL,
  callsign     VARCHAR(16),
  squawk       VARCHAR(8),
  nacp         SMALLINT,
  source       VARCHAR(24)  NOT NULL,
  source_id    VARCHAR(40),
  PRIMARY KEY (track_key, ts, source)
) PARTITION BY RANGE (ts);
CREATE INDEX ix_track_time ON da_track_point (ts);
CREATE INDEX ix_track_area ON da_track_point (lat, lng, ts);

-- ---------- 机器层 ----------
CREATE TABLE da_machine_task (
  task_id        VARCHAR(40) PRIMARY KEY,
  org_id         VARCHAR(32) NOT NULL,
  asset_id       VARCHAR(40) NOT NULL REFERENCES da_asset(id),
  model_name     VARCHAR(64) NOT NULL,
  model_version  VARCHAR(32) NOT NULL,
  superseded_by  VARCHAR(40),                     -- 同一素材的新任务
  stored_at      TIMESTAMPTZ NOT NULL,
  counts         JSONB       NOT NULL
);
CREATE INDEX ix_task_asset ON da_machine_task (asset_id, stored_at DESC);

CREATE TABLE da_segment (
  id               VARCHAR(40) PRIMARY KEY,
  org_id           VARCHAR(32) NOT NULL,
  asset_id         VARCHAR(40) NOT NULL REFERENCES da_asset(id),
  task_id          VARCHAR(40) NOT NULL REFERENCES da_machine_task(task_id),
  model_name       VARCHAR(64) NOT NULL,
  model_version    VARCHAR(32) NOT NULL,
  seq              INT         NOT NULL,
  start_ms         BIGINT,
  end_ms           BIGINT,
  speaker_label    VARCHAR(32),
  text             TEXT        NOT NULL,
  language         VARCHAR(8),
  confidence       REAL,
  translation      TEXT,
  translation_lang VARCHAR(8),
  superseded_by    VARCHAR(40),
  UNIQUE (asset_id, task_id, seq)
);

CREATE TABLE da_mention (
  id             VARCHAR(40) PRIMARY KEY,
  org_id         VARCHAR(32) NOT NULL,
  asset_id       VARCHAR(40) NOT NULL REFERENCES da_asset(id),
  task_id        VARCHAR(40) NOT NULL REFERENCES da_machine_task(task_id),
  segment_id     VARCHAR(40) REFERENCES da_segment(id),
  text           TEXT        NOT NULL,
  entity_type    VARCHAR(32) NOT NULL,
  identifiers    JSONB       NOT NULL DEFAULT '{}',
  match_keys     TEXT[]      NOT NULL,
  char_start     INT,
  char_end       INT,
  confidence     REAL,
  model_version  VARCHAR(32) NOT NULL,
  superseded_by  VARCHAR(40)
);
CREATE INDEX ix_mention_keys ON da_mention USING GIN (match_keys);
CREATE INDEX ix_mention_asset ON da_mention (asset_id);

CREATE TABLE da_assertion (
  id                 VARCHAR(40) PRIMARY KEY,
  org_id             VARCHAR(32) NOT NULL,
  asset_id           VARCHAR(40) NOT NULL REFERENCES da_asset(id),
  task_id            VARCHAR(40) NOT NULL REFERENCES da_machine_task(task_id),
  segment_id         VARCHAR(40) REFERENCES da_segment(id),
  subject_mention_id VARCHAR(40) NOT NULL REFERENCES da_mention(id),
  object_mention_id  VARCHAR(40) NOT NULL REFERENCES da_mention(id),
  relation_type      VARCHAR(32) NOT NULL,
  snippet            TEXT,
  snippet_translated TEXT,
  confidence         REAL,
  model_version      VARCHAR(32) NOT NULL,
  superseded_by      VARCHAR(40)
);
CREATE INDEX ix_assertion_asset ON da_assertion (asset_id);

-- 向量：暂存为 REAL[]（见第 10 章：pgvector 待部署环境确定后启用）
CREATE TABLE da_embedding (
  id          VARCHAR(40) PRIMARY KEY,
  org_id      VARCHAR(32) NOT NULL,
  owner_type  VARCHAR(16) NOT NULL CHECK (owner_type IN ('segment', 'kb_chunk', 'entity')),
  owner_id    VARCHAR(40) NOT NULL,
  task_id     VARCHAR(40) REFERENCES da_machine_task(task_id),
  model_name  VARCHAR(64) NOT NULL,
  dims        INT         NOT NULL,
  embedding   REAL[]      NOT NULL,
  UNIQUE (owner_type, owner_id, model_name)
);

-- ---------- 图谱 ----------
CREATE TABLE gr_entity (
  id                   VARCHAR(40)  PRIMARY KEY,
  org_id               VARCHAR(32)  NOT NULL,
  type                 VARCHAR(32)  NOT NULL,
  ontology_version     INT          NOT NULL,
  label                TEXT         NOT NULL,
  aliases              TEXT[]       NOT NULL DEFAULT '{}',
  match_keys           TEXT[]       NOT NULL DEFAULT '{}',
  identifiers          JSONB        NOT NULL DEFAULT '{}',
  properties           JSONB        NOT NULL DEFAULT '{}',
  public_entity_id     VARCHAR(40),
  origin               VARCHAR(16)  NOT NULL CHECK (origin IN ('EXTRACTED', 'REFERENCE', 'MANUAL')),
  curated              BOOLEAN      NOT NULL DEFAULT FALSE,
  lat                  DOUBLE PRECISION CHECK (lat BETWEEN -90 AND 90),
  lng                  DOUBLE PRECISION CHECK (lng BETWEEN -180 AND 180),
  tier                 VARCHAR(12)  NOT NULL CHECK (tier IN ('CANDIDATE', 'TRUSTED')),
  state                VARCHAR(24)  NOT NULL CHECK (state IN ('active', 'dormant', 'denied', 'merged')),
  machine_confidence   REAL,
  analyst_rating       SMALLINT CHECK (analyst_rating BETWEEN 1 AND 6),
  first_seen           TIMESTAMPTZ,
  last_seen            TIMESTAMPTZ,
  merged_into          VARCHAR(40),
  promoted_by_approval VARCHAR(40),
  version              INT          NOT NULL,
  created_at           TIMESTAMPTZ  NOT NULL,
  updated_at           TIMESTAMPTZ  NOT NULL,
  CONSTRAINT ck_public_entity_candidate CHECK (org_id <> 'PUBLIC' OR (tier = 'CANDIDATE' AND public_entity_id IS NULL)),
  CHECK ((tier = 'TRUSTED') = (promoted_by_approval IS NOT NULL)),
  CHECK ((state = 'merged') = (merged_into IS NOT NULL)),
  CHECK ((lat IS NULL) = (lng IS NULL))
);
CREATE INDEX ix_entity_keys ON gr_entity USING GIN (match_keys);
CREATE INDEX ix_entity_org_type ON gr_entity (org_id, type);
CREATE INDEX ix_entity_public ON gr_entity (public_entity_id) WHERE public_entity_id IS NOT NULL;

CREATE TABLE gr_relation (
  id                     VARCHAR(40) PRIMARY KEY,
  org_id                 VARCHAR(32) NOT NULL,
  source_entity_id       VARCHAR(40) NOT NULL REFERENCES gr_entity(id),
  target_entity_id       VARCHAR(40) NOT NULL REFERENCES gr_entity(id),
  type                   VARCHAR(32) NOT NULL,
  ontology_version       INT         NOT NULL,
  valid_from             TIMESTAMPTZ,
  valid_to               TIMESTAMPTZ,
  description            TEXT,
  tier                   VARCHAR(12) NOT NULL CHECK (tier IN ('CANDIDATE', 'TRUSTED')),
  state                  VARCHAR(24) NOT NULL CHECK (state IN ('system_discovered', 'pending_confirmation',
                           'analyst_confirmed', 'verified', 'denied', 'expired', 'revoked')),
  machine_confidence     REAL,
  corroboration_strength VARCHAR(8)  CHECK (corroboration_strength IN ('weak', 'mid', 'strong')),
  admiralty_reliability  CHAR(1)     CHECK (admiralty_reliability IN ('A', 'B', 'C', 'D', 'E', 'F')),
  admiralty_credibility  CHAR(1)     CHECK (admiralty_credibility IN ('1', '2', '3', '4', '5', '6')),
  first_seen             TIMESTAMPTZ,
  last_seen              TIMESTAMPTZ,
  promoted_by_approval   VARCHAR(40),
  adopted_from           VARCHAR(40),
  curated                BOOLEAN     NOT NULL DEFAULT FALSE,
  version                INT         NOT NULL,
  created_at             TIMESTAMPTZ NOT NULL,
  updated_at             TIMESTAMPTZ NOT NULL,
  CHECK (org_id <> 'PUBLIC' OR tier = 'CANDIDATE'),
  CHECK ((tier = 'TRUSTED') = (promoted_by_approval IS NOT NULL)),
  CHECK (valid_to IS NULL OR valid_from IS NULL OR valid_to >= valid_from)
);
CREATE INDEX ix_relation_source ON gr_relation (source_entity_id);
CREATE INDEX ix_relation_target ON gr_relation (target_entity_id);

CREATE TABLE gr_evidence (
  id               VARCHAR(40) PRIMARY KEY,
  org_id           VARCHAR(32) NOT NULL,
  relation_id      VARCHAR(40) REFERENCES gr_relation(id),
  entity_id        VARCHAR(40) REFERENCES gr_entity(id),
  asset_id         VARCHAR(40) NOT NULL,
  asset_org_id     VARCHAR(32) NOT NULL,
  segment_id       VARCHAR(40) REFERENCES da_segment(id),
  assertion_id     VARCHAR(40) REFERENCES da_assertion(id),
  source_family    VARCHAR(16) NOT NULL CHECK (source_family IN ('sigint', 'osint', 'air_picture')),
  captured_at      TIMESTAMPTZ NOT NULL,
  snippet          TEXT,
  created_at       TIMESTAMPTZ NOT NULL,
  -- 组合外键：asset_org_id 必须是素材真实的归属，调用方无法伪造
  FOREIGN KEY (asset_id, asset_org_id) REFERENCES da_asset (id, org_id),
  CHECK (asset_org_id IN (org_id, 'PUBLIC')),
  CHECK ((relation_id IS NULL) <> (entity_id IS NULL))
);
CREATE INDEX ix_evidence_relation ON gr_evidence (relation_id);
CREATE INDEX ix_evidence_entity ON gr_evidence (entity_id);

CREATE TABLE gr_assessment (
  id               VARCHAR(40) PRIMARY KEY,
  org_id           VARCHAR(32) NOT NULL CHECK (org_id <> 'PUBLIC'),
  title            TEXT        NOT NULL,
  statement        TEXT        NOT NULL,
  state            VARCHAR(24) NOT NULL CHECK (state IN ('pending_confirmation', 'analyst_confirmed', 'verified',
                     'denied', 'expired', 'revoked', 'superseded')),
  basis            JSONB       NOT NULL,          -- [{"type":"relation","id":"…","version":3}]
  analyst_rating   SMALLINT CHECK (analyst_rating BETWEEN 1 AND 6),
  valid_until      TIMESTAMPTZ,
  superseded_by    VARCHAR(40),
  approval_id      VARCHAR(40),
  version          INT         NOT NULL,
  created_by       VARCHAR(40) NOT NULL,
  created_at       TIMESTAMPTZ NOT NULL,
  updated_at       TIMESTAMPTZ NOT NULL,
  CHECK (state <> 'verified' OR approval_id IS NOT NULL)
);
CREATE INDEX ix_assessment_basis ON gr_assessment USING GIN (basis jsonb_path_ops);

-- 版本记录
CREATE TABLE da_object_version (
  object_type  VARCHAR(16) NOT NULL CHECK (object_type IN ('entity', 'relation', 'assessment')),
  object_id    VARCHAR(40) NOT NULL,
  version      INT         NOT NULL,
  org_id       VARCHAR(32) NOT NULL,
  changed_by   VARCHAR(48) NOT NULL,
  changed_at   TIMESTAMPTZ NOT NULL,
  reason       TEXT        NOT NULL,
  approval_id  VARCHAR(40),
  diff         JSONB       NOT NULL,
  snapshot     JSONB       NOT NULL,
  PRIMARY KEY (object_type, object_id, version)
);

-- 本体缓存（平台级，来自业务服务）
CREATE TABLE da_ontology (
  version     INT         PRIMARY KEY,
  body        JSONB       NOT NULL,
  fetched_at  TIMESTAMPTZ NOT NULL
);

-- ---------- 行级安全 ----------
CREATE FUNCTION pg_temp.da_org_rls(t text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
  EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
  EXECUTE format($p$CREATE POLICY %1$s_org_select ON %1$I FOR SELECT USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true) OR (org_id = 'PUBLIC' AND coalesce(current_setting('app.org_id', true), '') <> ''))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_insert ON %1$I FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_update ON %1$I FOR UPDATE USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true)) WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_delete ON %1$I FOR DELETE USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
END $$;
SELECT pg_temp.da_org_rls(t) FROM unnest(ARRAY['da_asset', 'da_track_point', 'da_machine_task', 'da_segment', 'da_mention',
  'da_assertion', 'da_embedding', 'gr_entity', 'gr_relation', 'gr_evidence', 'gr_assessment', 'da_object_version']) AS t;

-- ---------- 受控的跨组织操作（SECURITY DEFINER，只返回最少的信息） ----------

-- 航迹分区：创建 [from_day, to_day] 的日分区，删除早于 keep_days 的分区
CREATE FUNCTION da_ensure_track_partitions(from_day date, to_day date) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE d date;
BEGIN
  IF to_day - from_day > 31 THEN
    RAISE EXCEPTION 'range too large';
  END IF;
  d := from_day;
  WHILE d <= to_day LOOP
    EXECUTE format('CREATE TABLE IF NOT EXISTS %I PARTITION OF da_track_point FOR VALUES FROM (%L) TO (%L)',
                   'da_track_point_' || to_char(d, 'YYYYMMDD'), d::timestamptz, (d + 1)::timestamptz);
    d := d + 1;
  END LOOP;
END $$;

CREATE FUNCTION da_drop_track_partitions(keep_days int) RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE r record; n int := 0;
BEGIN
  FOR r IN SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
           WHERE i.inhparent = 'da_track_point'::regclass
             AND c.relname ~ '^da_track_point_[0-9]{8}$'
             AND to_date(right(c.relname, 8), 'YYYYMMDD') < current_date - keep_days LOOP
    EXECUTE format('DROP TABLE %I', r.relname);
    n := n + 1;
  END LOOP;
  RETURN n;
END $$;

-- 过期未完成的登记：只返回 ID 和组织，由应用在各自组织下处理
CREATE FUNCTION da_expired_uploads(before timestamptz, max_rows int) RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT a.id, a.org_id FROM da_asset a
  WHERE a.status = 'UPLOADING' AND a.upload_expires_at < before
  ORDER BY a.upload_expires_at LIMIT max_rows
$$;

-- 图谱对象变化时，找出以它为依据的各组织研判结论（公共对象会被各组织引用）。只返回发通知所需的 ID、组织、标题、作者
CREATE FUNCTION da_assessments_based_on(obj_type text, obj_id text)
  RETURNS TABLE (id varchar, org_id varchar, title text, created_by varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT a.id, a.org_id, a.title, a.created_by FROM gr_assessment a
  WHERE a.basis @> jsonb_build_array(jsonb_build_object('type', obj_type, 'id', obj_id))
    AND a.state NOT IN ('denied', 'expired', 'revoked', 'superseded')
$$;

REVOKE ALL ON FUNCTION da_ensure_track_partitions(date, date), da_drop_track_partitions(int),
  da_expired_uploads(timestamptz, int), da_assessments_based_on(text, text) FROM PUBLIC;

-- ---------- 授权 ----------
GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON sdk_outbox, sdk_consumed_event, da_asset, da_track_point, da_machine_task,
  da_segment, da_mention, da_assertion, da_embedding, gr_entity, gr_relation, gr_evidence, gr_assessment TO ${app_role};
-- 版本记录只追加
GRANT SELECT, INSERT ON da_object_version TO ${app_role};
GRANT SELECT, INSERT, UPDATE ON da_ontology TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE sdk_outbox_id_seq TO ${app_role};
GRANT EXECUTE ON FUNCTION da_ensure_track_partitions(date, date), da_drop_track_partitions(int),
  da_expired_uploads(timestamptz, int), da_assessments_based_on(text, text) TO ${app_role};
