-- 融合研判工作台（doc/融合研判工作台与AI研判摘要设计.md 4.1、10.2）：会话（范围、钉选、笔记）和每次 AI 研判的结果。
-- 按组织可见；只有创建人可以修改（在服务中检查）。
CREATE TABLE biz_fusion_session (
  id              VARCHAR(40)   PRIMARY KEY,
  org_id          VARCHAR(32)   NOT NULL,
  owner_id        VARCHAR(48)   NOT NULL,
  title           VARCHAR(200)  NOT NULL DEFAULT '',
  scope           JSONB         NOT NULL,
  pinned          JSONB         NOT NULL DEFAULT '[]',
  notes           TEXT          NOT NULL DEFAULT '',
  assessment_ids  VARCHAR(40)[] NOT NULL DEFAULT '{}',
  status          VARCHAR(10)   NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'ARCHIVED')),
  version         INT           NOT NULL DEFAULT 1,
  created_at      TIMESTAMPTZ   NOT NULL,
  updated_at      TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_fusion_session_org ON biz_fusion_session (org_id, status, updated_at DESC);
ALTER TABLE biz_fusion_session ENABLE ROW LEVEL SECURITY;
ALTER TABLE biz_fusion_session FORCE ROW LEVEL SECURITY;
CREATE POLICY biz_fusion_session_org ON biz_fusion_session USING (org_id = current_setting('app.org_id', true))
  WITH CHECK (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE ON biz_fusion_session TO ${app_role};

-- 研判历史：业务服务转发 SSE 时读取 done 事件保存，本组织成员都能看到（模型服务的问答记录按人隔离）
CREATE TABLE biz_fusion_brief (
  id            VARCHAR(40)   PRIMARY KEY,
  org_id        VARCHAR(32)   NOT NULL,
  session_id    VARCHAR(40)   NOT NULL REFERENCES biz_fusion_session (id),
  account_id    VARCHAR(48)   NOT NULL,
  mode          VARCHAR(10)   NOT NULL CHECK (mode IN ('brief', 'followup')),
  question      TEXT,
  status        VARCHAR(16)   NOT NULL,
  result        JSONB         NOT NULL,
  object_count  INT           NOT NULL,
  scope_version INT           NOT NULL,
  at            TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_fusion_brief_session ON biz_fusion_brief (session_id, at DESC);
ALTER TABLE biz_fusion_brief ENABLE ROW LEVEL SECURITY;
ALTER TABLE biz_fusion_brief FORCE ROW LEVEL SECURITY;
CREATE POLICY biz_fusion_brief_select ON biz_fusion_brief FOR SELECT USING (org_id = current_setting('app.org_id', true));
CREATE POLICY biz_fusion_brief_insert ON biz_fusion_brief FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT ON biz_fusion_brief TO ${app_role};
