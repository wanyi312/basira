-- PostGIS（待确认问题第 40 项）。部署时启用：DATA_FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/ext，同时 DATA_EXT_POSTGIS=true。
-- 扩展需要数据库超级用户先创建（运维脚本 CREATE EXTENSION postgis）；这里的 IF NOT EXISTS 只在迁移账号有权限时生效。
CREATE EXTENSION IF NOT EXISTS postgis;

-- 由 lat/lng 生成的点（几何类型，SRID 4326），带 GiST 索引；应用仍只写 lat/lng。
ALTER TABLE da_asset ADD COLUMN geom geometry(Point, 4326)
  GENERATED ALWAYS AS (CASE WHEN lat IS NULL THEN NULL ELSE ST_SetSRID(ST_MakePoint(lng, lat), 4326) END) STORED;
CREATE INDEX ix_da_asset_geom ON da_asset USING gist (geom);

ALTER TABLE gr_entity ADD COLUMN geom geometry(Point, 4326)
  GENERATED ALWAYS AS (CASE WHEN lat IS NULL THEN NULL ELSE ST_SetSRID(ST_MakePoint(lng, lat), 4326) END) STORED;
CREATE INDEX ix_gr_entity_geom ON gr_entity USING gist (geom);

-- 分区表：在父表上加生成列和索引，现有和以后的分区都会继承
ALTER TABLE da_track_point ADD COLUMN geom geometry(Point, 4326)
  GENERATED ALWAYS AS (ST_SetSRID(ST_MakePoint(lng, lat), 4326)) STORED;
CREATE INDEX ix_da_track_point_geom ON da_track_point USING gist (geom);
