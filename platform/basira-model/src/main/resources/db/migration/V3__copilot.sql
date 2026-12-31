-- 问答与报告起草（《模型引擎服务详细设计》第 5 章；待确认问题第 43 项）。
-- 记录保留 90 天，按组织隔离；只有提问人本人和组织管理员能查看（应用层检查）。
CREATE TABLE me_copilot_turn (
  id              VARCHAR(40) PRIMARY KEY,
  org_id          VARCHAR(32) NOT NULL,
  kind            VARCHAR(8)  NOT NULL CHECK (kind IN ('copilot', 'draft')),
  session_id      VARCHAR(40) NOT NULL,
  account_id      VARCHAR(32) NOT NULL,
  question        TEXT        NOT NULL,
  answer          TEXT,
  citations       JSONB       NOT NULL DEFAULT '[]',
  unsupported     BOOLEAN     NOT NULL DEFAULT FALSE,     -- 删除过虚构的引用，或回答没有引用
  status          VARCHAR(12) NOT NULL CHECK (status IN ('OK', 'NO_SOURCES', 'FAILED')),
  provider_id     VARCHAR(40),
  prompt_version  INT,
  at              TIMESTAMPTZ NOT NULL
);
CREATE INDEX ix_copilot_session ON me_copilot_turn (session_id, at);
CREATE INDEX ix_copilot_at ON me_copilot_turn (at);

ALTER TABLE me_copilot_turn ENABLE ROW LEVEL SECURITY;
ALTER TABLE me_copilot_turn FORCE ROW LEVEL SECURITY;
CREATE POLICY me_copilot_turn_org_select ON me_copilot_turn FOR SELECT USING (org_id = current_setting('app.org_id', true));
CREATE POLICY me_copilot_turn_org_insert ON me_copilot_turn FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT ON me_copilot_turn TO ${app_role};

-- 90 天前的记录（跨组织清理，由每日维护调用）
CREATE FUNCTION me_copilot_purge(keep_days int) RETURNS int
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE n int;
BEGIN
  DELETE FROM me_copilot_turn WHERE at < now() - make_interval(days => keep_days);
  GET DIAGNOSTICS n = ROW_COUNT;
  RETURN n;
END $$;
REVOKE ALL ON FUNCTION me_copilot_purge(int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION me_copilot_purge(int) TO ${app_role};

INSERT INTO me_capability_setting (capability, external_public_allowed, updated_at, updated_by) VALUES
  ('copilot', true, now(), 'system'), ('draft', true, now(), 'system')
ON CONFLICT (capability) DO NOTHING;
