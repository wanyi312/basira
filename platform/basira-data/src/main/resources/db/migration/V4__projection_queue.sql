-- 投影队列（待确认问题第 40 项：第一期使用 Elasticsearch 检索、Neo4j 图遍历）。
-- 素材、实体、关系写入时在同一事务中登记；后台任务写入 ES / Neo4j，失败重试。同一对象未处理的登记合并为一条。
CREATE TABLE da_projection_queue (
  id               BIGSERIAL    PRIMARY KEY,
  org_id           VARCHAR(32)  NOT NULL,
  target           VARCHAR(8)   NOT NULL CHECK (target IN ('es', 'neo4j')),
  kind             VARCHAR(16)  NOT NULL CHECK (kind IN ('asset', 'entity', 'relation')),
  ref_id           VARCHAR(40)  NOT NULL,
  attempts         INT          NOT NULL DEFAULT 0,
  gen              INT          NOT NULL DEFAULT 0,          -- 每次重新登记加 1：处理期间又有变化时不删除
  next_attempt_at  TIMESTAMPTZ  NOT NULL,
  last_error       TEXT,
  created_at       TIMESTAMPTZ  NOT NULL,
  UNIQUE (target, kind, ref_id)
);
CREATE INDEX ix_projection_due ON da_projection_queue (next_attempt_at);

ALTER TABLE da_projection_queue ENABLE ROW LEVEL SECURITY;
ALTER TABLE da_projection_queue FORCE ROW LEVEL SECURITY;
CREATE POLICY da_projection_queue_org ON da_projection_queue FOR ALL
  USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))
  WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE, DELETE ON da_projection_queue TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE da_projection_queue_id_seq TO ${app_role};

-- 领取到期的登记（跨组织，只返回处理所需的字段），并推迟下次尝试时间作为租约
CREATE FUNCTION da_projection_claim(now_at timestamptz, lease_seconds int, max_rows int)
  RETURNS TABLE (id bigint, org_id varchar, target varchar, kind varchar, ref_id varchar, attempts int, gen int)
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public AS $$
  UPDATE da_projection_queue q SET next_attempt_at = now_at + make_interval(secs => lease_seconds)
  WHERE q.id IN (SELECT p.id FROM da_projection_queue p WHERE p.next_attempt_at <= now_at
                 ORDER BY p.next_attempt_at LIMIT max_rows FOR UPDATE SKIP LOCKED)
  RETURNING q.id, q.org_id, q.target, q.kind, q.ref_id, q.attempts, q.gen
$$;

-- 重建：为全部对象登记（平台管理员在管理台触发，见 /admin/projections/rebuild）
CREATE FUNCTION da_projection_rebuild(tgt text, now_at timestamptz) RETURNS int
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public AS $$
DECLARE n int := 0; c int;
BEGIN
  IF tgt NOT IN ('es', 'neo4j') THEN RAISE EXCEPTION 'unknown projection target %', tgt; END IF;
  IF tgt = 'es' THEN
    INSERT INTO da_projection_queue (org_id, target, kind, ref_id, next_attempt_at, created_at)
    SELECT a.org_id, 'es', 'asset', a.id, now_at, now_at FROM da_asset a
    WHERE a.status IN ('STORED', 'PROCESSING', 'PROCESSED', 'FAILED')
    ON CONFLICT (target, kind, ref_id) DO UPDATE SET next_attempt_at = now_at, attempts = 0, gen = da_projection_queue.gen + 1;
    GET DIAGNOSTICS n = ROW_COUNT;
  ELSE
    INSERT INTO da_projection_queue (org_id, target, kind, ref_id, next_attempt_at, created_at)
    SELECT e.org_id, 'neo4j', 'entity', e.id, now_at, now_at FROM gr_entity e
    ON CONFLICT (target, kind, ref_id) DO UPDATE SET next_attempt_at = now_at, attempts = 0, gen = da_projection_queue.gen + 1;
    GET DIAGNOSTICS n = ROW_COUNT;
    INSERT INTO da_projection_queue (org_id, target, kind, ref_id, next_attempt_at, created_at)
    SELECT r.org_id, 'neo4j', 'relation', r.id, now_at, now_at FROM gr_relation r
    ON CONFLICT (target, kind, ref_id) DO UPDATE SET next_attempt_at = now_at, attempts = 0, gen = da_projection_queue.gen + 1;
    GET DIAGNOSTICS c = ROW_COUNT;
    n := n + c;
  END IF;
  RETURN n;
END $$;
-- 积压统计（跨组织，只返回计数）
CREATE FUNCTION da_projection_backlog()
  RETURNS TABLE (target varchar, kind varchar, pending bigint, max_attempts int, oldest timestamptz)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT q.target, q.kind, count(*), max(q.attempts), min(q.created_at) FROM da_projection_queue q
  GROUP BY q.target, q.kind ORDER BY q.target, q.kind
$$;
REVOKE ALL ON FUNCTION da_projection_claim(timestamptz, int, int), da_projection_rebuild(text, timestamptz), da_projection_backlog() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION da_projection_claim(timestamptz, int, int), da_projection_rebuild(text, timestamptz), da_projection_backlog() TO ${app_role};
