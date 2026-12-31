-- H3 扩展（h3-pg，PGDG 软件包 postgresql-16-h3，amd64 与 arm64 都有；deploy/images/postgres 已安装）。
-- 启用：DATA_FLYWAY_LOCATIONS 加上 classpath:db/ext-h3，并设 DATA_EXT_H3=true。
-- 地理栅格图层据此计算格子中心（写入时）和边界（读取时），并支持按范围查询。
CREATE EXTENSION IF NOT EXISTS h3;
