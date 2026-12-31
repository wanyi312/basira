-- 航迹参与交叉印证（doc/航迹参与交叉印证设计.md 第 4 章）

-- 特征出现的位置范围：按地点找附近有特征的航迹（4.2 候选航迹）、航迹侧触发（4.1）
ALTER TABLE biz_track_feature ADD COLUMN min_lat DOUBLE PRECISION, ADD COLUMN max_lat DOUBLE PRECISION,
  ADD COLUMN min_lng DOUBLE PRECISION, ADD COLUMN max_lng DOUBLE PRECISION;

-- 印证记录引用的航迹（4.4）：每个记录版本一组；counted = false 的是只有一个锚点的"弱关联候选"，只供参考、不加分
CREATE TABLE biz_corroboration_track (
  corroboration_id  VARCHAR(40)  NOT NULL,
  org_id            VARCHAR(32)  NOT NULL,
  record_version    INT          NOT NULL,
  track_key         VARCHAR(32)  NOT NULL,
  track_kind        VARCHAR(8)   NOT NULL,
  callsign          VARCHAR(16),
  counted           BOOLEAN      NOT NULL,
  anchors           TEXT[]       NOT NULL,
  link_strength     VARCHAR(8),
  entity_id         VARCHAR(40),
  location_id       VARCHAR(40),
  closest_km        DOUBLE PRECISION,
  closest_at        TIMESTAMPTZ,
  bearing_delta_deg DOUBLE PRECISION,
  approaching       BOOLEAN,
  features          TEXT[]       NOT NULL DEFAULT '{}',
  methods           TEXT[]       NOT NULL DEFAULT '{}',
  segment_from      TIMESTAMPTZ  NOT NULL,
  segment_to        TIMESTAMPTZ  NOT NULL,
  note              TEXT,
  PRIMARY KEY (corroboration_id, record_version, track_key)
);

-- 关系的关注点（4.1 航迹侧触发）：每次印证时按关系重写。geo 为关系涉及的有坐标地点，track 为两端实体对应的航迹。
-- 航迹出现新特征时，按位置、航迹键和时间找到关系，登记重新印证；triggered_at 限制同一关系的触发频率。
CREATE TABLE biz_corroboration_watch (
  id           BIGSERIAL    PRIMARY KEY,
  org_id       VARCHAR(32)  NOT NULL,
  relation_id  VARCHAR(40)  NOT NULL,
  kind         VARCHAR(8)   NOT NULL CHECK (kind IN ('geo', 'track')),
  track_key    VARCHAR(32),
  lat          DOUBLE PRECISION,
  lng          DOUBLE PRECISION,
  radius_km    DOUBLE PRECISION,
  from_ts      TIMESTAMPTZ  NOT NULL,
  to_ts        TIMESTAMPTZ  NOT NULL,
  triggered_at TIMESTAMPTZ,
  CHECK ((kind = 'geo' AND lat IS NOT NULL AND lng IS NOT NULL AND radius_km > 0) OR (kind = 'track' AND track_key IS NOT NULL))
);
CREATE INDEX ix_corroboration_watch_rel ON biz_corroboration_watch (org_id, relation_id);
CREATE INDEX ix_corroboration_watch_key ON biz_corroboration_watch (track_key) WHERE kind = 'track';
CREATE INDEX ix_corroboration_watch_time ON biz_corroboration_watch (to_ts);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['biz_corroboration_track', 'biz_corroboration_watch'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    -- 关注点表不加 FORCE：跨组织查找只经由下面的 SECURITY DEFINER 函数（以表所有者身份执行，不受行级安全限制）；
    -- 应用账号不是所有者，行级安全照样生效
    IF t <> 'biz_corroboration_watch' THEN
      EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    END IF;
    EXECUTE format($p$CREATE POLICY %1$s_org_select ON %1$I FOR SELECT USING (org_id = current_setting('app.org_id', true))$p$, t);
    EXECUTE format($p$CREATE POLICY %1$s_org_insert ON %1$I FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true))$p$, t);
    EXECUTE format($p$CREATE POLICY %1$s_org_update ON %1$I FOR UPDATE USING (org_id = current_setting('app.org_id', true)) WITH CHECK (org_id = current_setting('app.org_id', true))$p$, t);
    EXECUTE format($p$CREATE POLICY %1$s_org_delete ON %1$I FOR DELETE USING (org_id = current_setting('app.org_id', true))$p$, t);
  END LOOP;
END $$;
GRANT SELECT, INSERT, UPDATE, DELETE ON biz_corroboration_track, biz_corroboration_watch TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE biz_corroboration_watch_id_seq TO ${app_role};

-- 航迹侧触发（受控的跨组织操作，只返回组织和关系编号）：航迹 p_key 在 [p_from, p_to] 内、在给定范围出现了特征，
-- 找出关注这条航迹或这个位置的关系；同一关系 p_quiet 内只触发一次。范围按纬度 1° ≈ 111 公里近似。
CREATE FUNCTION biz_corroboration_watch_hits(p_key varchar, p_from timestamptz, p_to timestamptz, p_min_lat double precision,
                                             p_max_lat double precision, p_min_lng double precision, p_max_lng double precision,
                                             p_now timestamptz, p_quiet interval)
RETURNS TABLE (org_id varchar, relation_id varchar)
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public AS $$
  UPDATE biz_corroboration_watch w SET triggered_at = p_now
  WHERE (w.org_id, w.relation_id) IN (
    SELECT DISTINCT x.org_id, x.relation_id FROM biz_corroboration_watch x
    WHERE x.from_ts <= p_to AND x.to_ts >= p_from
      AND ((x.kind = 'track' AND x.track_key = p_key)
        OR (x.kind = 'geo' AND x.lat BETWEEN p_min_lat - x.radius_km / 111.0 AND p_max_lat + x.radius_km / 111.0
            AND x.lng BETWEEN p_min_lng - x.radius_km / (111.0 * greatest(cos(radians(x.lat)), 0.1))
                          AND p_max_lng + x.radius_km / (111.0 * greatest(cos(radians(x.lat)), 0.1))))
      AND NOT EXISTS (SELECT 1 FROM biz_corroboration_watch y WHERE y.org_id = x.org_id AND y.relation_id = x.relation_id
                      AND y.triggered_at >= p_now - p_quiet)
    LIMIT 200)
  RETURNING w.org_id, w.relation_id
$$;
REVOKE ALL ON FUNCTION biz_corroboration_watch_hits(varchar, timestamptz, timestamptz, double precision, double precision,
  double precision, double precision, timestamptz, interval) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION biz_corroboration_watch_hits(varchar, timestamptz, timestamptz, double precision, double precision,
  double precision, double precision, timestamptz, interval) TO ${app_role};

-- 过期的关注点由维护任务清理（时间窗结束 30 天后）
CREATE FUNCTION biz_corroboration_watch_purge(p_before timestamptz) RETURNS int
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public AS $$
  WITH d AS (DELETE FROM biz_corroboration_watch WHERE to_ts < p_before RETURNING 1) SELECT count(*)::int FROM d
$$;
REVOKE ALL ON FUNCTION biz_corroboration_watch_purge(timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION biz_corroboration_watch_purge(timestamptz) TO ${app_role};
