-- 按需搜索（信源设计 3.1、5）：信源可以是按需模式；搜索记录归发起组织。
ALTER TABLE src_source DROP CONSTRAINT IF EXISTS src_source_mode_check;
ALTER TABLE src_source ALTER COLUMN mode TYPE VARCHAR(10);
ALTER TABLE src_source ADD CONSTRAINT src_source_mode_check CHECK (mode IN ('POLL', 'STREAM', 'BATCH', 'ON_DEMAND'));

CREATE TABLE src_search_request (
  id            VARCHAR(40) PRIMARY KEY,
  org_id        VARCHAR(32) NOT NULL,
  requester_id  VARCHAR(40) NOT NULL,
  source_id     VARCHAR(40) NOT NULL,
  query         TEXT        NOT NULL,
  status        VARCHAR(12) NOT NULL CHECK (status IN ('RUNNING', 'SUCCESS', 'FAILED')),
  result_count  INT,
  new_count     INT,
  asset_ids     VARCHAR(40)[],
  error         TEXT,
  created_at    TIMESTAMPTZ NOT NULL,
  finished_at   TIMESTAMPTZ
);
CREATE INDEX ix_search_org_time ON src_search_request (org_id, created_at DESC);
CREATE INDEX ix_search_requester_time ON src_search_request (requester_id, created_at DESC);

ALTER TABLE src_search_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE src_search_request FORCE ROW LEVEL SECURITY;
CREATE POLICY src_search_request_org_select ON src_search_request FOR SELECT
  USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
CREATE POLICY src_search_request_org_insert ON src_search_request FOR INSERT
  WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
CREATE POLICY src_search_request_org_update ON src_search_request FOR UPDATE
  USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))
  WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
CREATE POLICY src_search_request_org_delete ON src_search_request FOR DELETE
  USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE, DELETE ON src_search_request TO ${app_role};
