-- 地理栅格图层（3.1、信源 3.3）：按 H3 格子和日期保存，如 gnss_degradation（导航精度降级比例，gpsjam 每日数据）。
-- lat/lng 是格子中心：数据库装了 h3 扩展（db/ext-h3）时写入时计算，否则为空（接口只返回格子编号和指标）。
CREATE TABLE da_geo_layer (
  org_id      VARCHAR(32)  NOT NULL,
  layer       VARCHAR(32)  NOT NULL,
  h3_index    VARCHAR(16)  NOT NULL,
  day         DATE         NOT NULL,
  metrics     JSONB        NOT NULL,
  lat         DOUBLE PRECISION,
  lng         DOUBLE PRECISION,
  source_id   VARCHAR(40)  NOT NULL,
  updated_at  TIMESTAMPTZ  NOT NULL,
  PRIMARY KEY (layer, h3_index, day, org_id)
);
CREATE INDEX ix_geo_layer_day ON da_geo_layer (layer, day);

ALTER TABLE da_geo_layer ENABLE ROW LEVEL SECURITY;
ALTER TABLE da_geo_layer FORCE ROW LEVEL SECURITY;
CREATE POLICY da_geo_layer_org_select ON da_geo_layer FOR SELECT USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true) OR (org_id = 'PUBLIC' AND coalesce(current_setting('app.org_id', true), '') <> ''));
CREATE POLICY da_geo_layer_org_insert ON da_geo_layer FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY da_geo_layer_org_update ON da_geo_layer FOR UPDATE USING (org_id = current_setting('app.org_id', true))
  WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY da_geo_layer_org_delete ON da_geo_layer FOR DELETE USING (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE, DELETE ON da_geo_layer TO ${app_role};
