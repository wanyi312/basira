-- 地名库同名核对表（doc/航迹参与交叉印证设计.md 11.3）：关注区域外人口 ≥ 10 万的城市名、全部国家名。
-- 区域内的候选如果与这些名字同名（Kabul、Lima、Philadelphia、Mexico……），不自动采用，留给人选。
CREATE TABLE geo_gazetteer_global (
  key         TEXT        NOT NULL,
  kind        VARCHAR(8)  NOT NULL CHECK (kind IN ('city', 'country')),
  population  BIGINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (key, kind)
);
GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON geo_gazetteer_global TO ${app_role};

-- 自动采用的坐标在 geo_checked 中记为 auto:<地名库版本>；地名库更新后按新规则复核，不再成立的清除。
-- 人工选择、人工填写的坐标 geo_checked 为空，不复核。到本迁移为止的地名库坐标都是自动采用的。
UPDATE gr_entity SET geo_checked = 'auto:' || coalesce(geo_checked, '') WHERE geo_source = 'gazetteer';

CREATE FUNCTION gr_entities_geo_auto(gaz_version text, max_rows int)
  RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT e.id, e.org_id FROM gr_entity e
  WHERE e.geo_source = 'gazetteer' AND e.geo_checked LIKE 'auto:%' AND e.geo_checked <> 'auto:' || gaz_version
  ORDER BY e.updated_at DESC
  LIMIT max_rows
$$;
REVOKE ALL ON FUNCTION gr_entities_geo_auto(text, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION gr_entities_geo_auto(text, int) TO ${app_role};
