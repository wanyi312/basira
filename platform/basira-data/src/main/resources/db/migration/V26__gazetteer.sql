-- 地点坐标（doc/航迹参与交叉印证设计.md 3.1）：坐标来源、精度，离线地名库。
-- 坐标来源：manual 人工填写；text 原文给出的坐标；gazetteer 离线地名库（自动采用或人工从候选中选）。
ALTER TABLE gr_entity
  ADD COLUMN geo_source VARCHAR(16) CHECK (geo_source IN ('manual', 'text', 'gazetteer')),
  ADD COLUMN geo_precision_km DOUBLE PRECISION CHECK (geo_precision_km > 0),
  ADD COLUMN geo_ref VARCHAR(24),
  -- 已用哪一版地名库检查过（没有唯一候选的不再反复检查，地名库更新后重新检查）
  ADD COLUMN geo_checked VARCHAR(32);
UPDATE gr_entity SET geo_source = 'manual' WHERE lat IS NOT NULL;

-- 离线地名库：公共参考数据，不分组织。由数据服务启动时从镜像内的文件导入（版本不同时整表替换）。
CREATE TABLE geo_gazetteer (
  id            VARCHAR(24)  PRIMARY KEY,
  name          TEXT         NOT NULL,
  alt_names     TEXT[]       NOT NULL DEFAULT '{}',
  feature       VARCHAR(12)  NOT NULL,
  country       VARCHAR(2),
  lat           DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
  lng           DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
  population    BIGINT       NOT NULL DEFAULT 0,
  codes         TEXT[]       NOT NULL DEFAULT '{}',
  precision_km  DOUBLE PRECISION NOT NULL
);
-- 匹配键与实体的 match_keys 相同（n:归一化名称），另有代码键（n:omdb 等）
CREATE TABLE geo_gazetteer_key (
  key     TEXT         NOT NULL,
  gaz_id  VARCHAR(24)  NOT NULL REFERENCES geo_gazetteer (id) ON DELETE CASCADE,
  primary_name BOOLEAN NOT NULL DEFAULT false,
  PRIMARY KEY (key, gaz_id)
);
CREATE TABLE geo_gazetteer_meta (
  id         INT          PRIMARY KEY CHECK (id = 1),
  version    VARCHAR(32)  NOT NULL,
  row_count  INT          NOT NULL,
  loaded_at  TIMESTAMPTZ  NOT NULL
);
GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON geo_gazetteer, geo_gazetteer_key, geo_gazetteer_meta TO ${app_role};

-- 待检查的地点实体（跨组织，只返回 ID 和组织）
CREATE FUNCTION gr_entities_need_geo(types text[], gaz_version text, max_rows int)
  RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT e.id, e.org_id FROM gr_entity e
  WHERE e.type = ANY(types) AND e.lat IS NULL AND e.state = 'active'
    AND e.geo_checked IS DISTINCT FROM gaz_version
  ORDER BY e.updated_at DESC
  LIMIT max_rows
$$;
CREATE FUNCTION gr_mark_geo_checked(ids text[], gaz_version text) RETURNS int
LANGUAGE sql SECURITY DEFINER SET search_path = public AS $$
  WITH u AS (UPDATE gr_entity SET geo_checked = gaz_version WHERE id = ANY(ids) RETURNING 1) SELECT count(*)::int FROM u
$$;
REVOKE ALL ON FUNCTION gr_entities_need_geo(text[], text, int), gr_mark_geo_checked(text[], text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION gr_entities_need_geo(text[], text, int), gr_mark_geo_checked(text[], text) TO ${app_role};
