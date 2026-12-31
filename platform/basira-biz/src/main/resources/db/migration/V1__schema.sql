-- 业务服务。设计见《业务服务详细设计》第 9 章，实现差异见第 15 章。
-- 组织数据的表开启行级安全（只能读写 app.org_id 所在组织）；平台级配置（本体、流程模板）不分组织。
-- 后台任务需要跨组织扫描时，经 SECURITY DEFINER 函数只取得 ID 和所属组织，再切换到该组织处理。

-- ---------- 公共 SDK 的表 ----------
CREATE TABLE sdk_outbox (
  id               BIGSERIAL    PRIMARY KEY,
  event_id         VARCHAR(40)  NOT NULL UNIQUE,
  topic            VARCHAR(128) NOT NULL,
  msg_key          VARCHAR(128),
  headers          JSONB        NOT NULL,
  payload          JSONB        NOT NULL,
  status           VARCHAR(16)  NOT NULL,
  attempts         INT          NOT NULL DEFAULT 0,
  last_error       TEXT,
  next_attempt_at  TIMESTAMPTZ  NOT NULL,
  created_at       TIMESTAMPTZ  NOT NULL,
  sent_at          TIMESTAMPTZ
);
CREATE INDEX ix_outbox_pending ON sdk_outbox (next_attempt_at) WHERE status = 'PENDING';

CREATE TABLE sdk_consumed_event (
  event_id     VARCHAR(40) NOT NULL,
  consumer     VARCHAR(96) NOT NULL,
  consumed_at  TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (event_id, consumer)
);

-- ---------- 本体（平台级，8.1） ----------
CREATE TABLE bo_ontology (
  version       INT          PRIMARY KEY,
  status        VARCHAR(20)  NOT NULL CHECK (status IN ('DRAFT', 'PENDING_APPROVAL', 'PUBLISHED')),
  content       JSONB        NOT NULL,
  note          TEXT,
  created_by    VARCHAR(48)  NOT NULL,
  updated_at    TIMESTAMPTZ  NOT NULL,
  approval_id   VARCHAR(40),
  published_at  TIMESTAMPTZ,
  row_version   INT          NOT NULL DEFAULT 1
);
-- 同一时间最多一份草稿（含审批中）
CREATE UNIQUE INDEX ux_ontology_draft ON bo_ontology ((true)) WHERE status <> 'PUBLISHED';

-- ---------- 审批（第 7 章；自建流程引擎，见第 15 章） ----------
-- 流程模板（平台级）：mandatory = 必须审批的业务，组织不能取消审批
CREATE TABLE biz_process_template (
  biz_type    VARCHAR(48)  PRIMARY KEY,
  mandatory   BOOLEAN      NOT NULL,
  enabled     BOOLEAN      NOT NULL,
  nodes       JSONB        NOT NULL,
  version     INT          NOT NULL,
  updated_by  VARCHAR(48)  NOT NULL,
  updated_at  TIMESTAMPTZ  NOT NULL
);

CREATE TABLE biz_process_def (
  id          VARCHAR(40)  PRIMARY KEY,
  org_id      VARCHAR(32)  NOT NULL,
  biz_type    VARCHAR(48)  NOT NULL,
  version     INT          NOT NULL,
  enabled     BOOLEAN      NOT NULL,
  nodes       JSONB        NOT NULL,
  created_by  VARCHAR(48)  NOT NULL,
  created_at  TIMESTAMPTZ  NOT NULL,
  UNIQUE (org_id, biz_type, version)
);

CREATE TABLE biz_approval (
  id                   VARCHAR(40)  PRIMARY KEY,
  org_id               VARCHAR(32)  NOT NULL,
  biz_type             VARCHAR(48)  NOT NULL,
  biz_id               VARCHAR(48)  NOT NULL,
  biz_version          INT          NOT NULL,
  process_source       VARCHAR(48)  NOT NULL,       -- template:<version> 或 org:<def id>
  process_def_version  INT          NOT NULL,
  nodes                JSONB        NOT NULL,       -- 发起时的流程节点（进行中的审批按原版本走完）
  current_node         INT          NOT NULL,
  payload              JSONB        NOT NULL,       -- 业务处理器需要的参数
  submitter_id         VARCHAR(48)  NOT NULL,
  submitter_name       VARCHAR(128),
  status               VARCHAR(16)  NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
  title                TEXT         NOT NULL,
  stalled              BOOLEAN      NOT NULL DEFAULT false,
  submitted_at         TIMESTAMPTZ  NOT NULL,
  finished_at          TIMESTAMPTZ,
  version              INT          NOT NULL DEFAULT 1
);
CREATE UNIQUE INDEX uk_approval_pending ON biz_approval (org_id, biz_type, biz_id) WHERE status = 'PENDING';
CREATE INDEX ix_approval_submitter ON biz_approval (org_id, submitter_id, submitted_at DESC);

CREATE TABLE biz_approval_task (
  id            VARCHAR(40)  PRIMARY KEY,
  org_id        VARCHAR(32)  NOT NULL,
  approval_id   VARCHAR(40)  NOT NULL REFERENCES biz_approval(id),
  node_index    INT          NOT NULL,
  node_name     VARCHAR(64)  NOT NULL,
  role_code     VARCHAR(48)  NOT NULL,
  mode          VARCHAR(8)   NOT NULL CHECK (mode IN ('ANY', 'ALL')),
  candidates    TEXT[]       NOT NULL,
  status        VARCHAR(12)  NOT NULL CHECK (status IN ('OPEN', 'DONE', 'CANCELLED')),
  outcome       VARCHAR(12),
  completed_by  VARCHAR(48),
  task_version  INT          NOT NULL DEFAULT 1,
  due_at        TIMESTAMPTZ,
  overdue_sent  BOOLEAN      NOT NULL DEFAULT false,
  created_at    TIMESTAMPTZ  NOT NULL,
  completed_at  TIMESTAMPTZ
);
CREATE INDEX ix_task_open ON biz_approval_task (org_id, status) WHERE status = 'OPEN';
CREATE INDEX ix_task_approval ON biz_approval_task (approval_id);
CREATE INDEX ix_task_due ON biz_approval_task (due_at) WHERE status = 'OPEN' AND NOT overdue_sent;

CREATE TABLE biz_approval_action (
  id            VARCHAR(40)  PRIMARY KEY,
  org_id        VARCHAR(32)  NOT NULL,
  approval_id   VARCHAR(40)  NOT NULL REFERENCES biz_approval(id),
  task_id       VARCHAR(40),
  node_name     VARCHAR(64),
  actor_id      VARCHAR(48)  NOT NULL,
  action        VARCHAR(16)  NOT NULL CHECK (action IN ('SUBMIT', 'APPROVE', 'REJECT', 'TRANSFER', 'WITHDRAW')),
  comment       TEXT,
  acted_at      TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_action_approval ON biz_approval_action (approval_id, acted_at);

-- ---------- 对其他服务的异步调用（提升、合并、印证强度回写）：失败重试直到成功 ----------
CREATE TABLE biz_outbound (
  id               VARCHAR(40)  PRIMARY KEY,
  org_id           VARCHAR(32)  NOT NULL,
  kind             VARCHAR(32)  NOT NULL,
  ref_id           VARCHAR(48),
  payload          JSONB        NOT NULL,
  status           VARCHAR(12)  NOT NULL CHECK (status IN ('PENDING', 'DONE', 'FAILED')),
  attempts         INT          NOT NULL DEFAULT 0,
  last_error       TEXT,
  next_attempt_at  TIMESTAMPTZ  NOT NULL,
  created_at       TIMESTAMPTZ  NOT NULL,
  done_at          TIMESTAMPTZ
);
CREATE INDEX ix_outbound_due ON biz_outbound (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ix_outbound_ref ON biz_outbound (org_id, ref_id);

-- ---------- 关注范围 ----------
CREATE TABLE biz_watchlist (
  id          VARCHAR(40)  PRIMARY KEY,
  org_id      VARCHAR(32)  NOT NULL,
  name        VARCHAR(128) NOT NULL,
  status      VARCHAR(16)  NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED')),
  created_by  VARCHAR(48)  NOT NULL,
  updated_at  TIMESTAMPTZ  NOT NULL,
  version     INT          NOT NULL DEFAULT 1
);
CREATE TABLE biz_watchlist_item (
  id            VARCHAR(40)  PRIMARY KEY,
  org_id        VARCHAR(32)  NOT NULL,
  watchlist_id  VARCHAR(40)  NOT NULL REFERENCES biz_watchlist(id) ON DELETE CASCADE,
  kind          VARCHAR(16)  NOT NULL CHECK (kind IN ('ENTITY', 'KEYWORD', 'IDENTIFIER', 'AREA')),
  value         TEXT,                          -- 实体 ID、关键词、识别码匹配键
  area          JSONB                          -- {"polygon": [[lng, lat], ...]} 或 {"center": {...}, "radius_km": n}
);
CREATE INDEX ix_watch_item ON biz_watchlist_item (watchlist_id);

-- ---------- 消歧 ----------
CREATE TABLE biz_merge_suggestion (
  id              VARCHAR(40)   PRIMARY KEY,
  org_id          VARCHAR(32)   NOT NULL,
  kind            VARCHAR(16)   NOT NULL CHECK (kind IN ('MERGE', 'PUBLIC_LINK')),
  entity_id       VARCHAR(40)   NOT NULL,
  candidate_ids   VARCHAR(40)[] NOT NULL,
  reason          JSONB         NOT NULL,
  status          VARCHAR(16)   NOT NULL CHECK (status IN ('OPEN', 'PENDING_APPROVAL', 'ACCEPTED', 'REJECTED')),
  asset_id        VARCHAR(40),
  handled_by      VARCHAR(48),
  created_at      TIMESTAMPTZ   NOT NULL,
  updated_at      TIMESTAMPTZ   NOT NULL,
  version         INT           NOT NULL DEFAULT 1
);
CREATE INDEX ix_merge_open ON biz_merge_suggestion (org_id, status, created_at DESC);

-- 实体的身份依据（印证的身份维度）：identifier 1、name 0.5、doubt 0
CREATE TABLE biz_identity (
  org_id      VARCHAR(32)  NOT NULL,
  entity_id   VARCHAR(40)  NOT NULL,
  basis       VARCHAR(12)  NOT NULL CHECK (basis IN ('identifier', 'name', 'doubt')),
  updated_at  TIMESTAMPTZ  NOT NULL,
  PRIMARY KEY (org_id, entity_id)
);

-- 融合任务：组织 + 素材 + 预处理任务唯一（2.3 幂等）
CREATE TABLE biz_fusion (
  id          VARCHAR(40)  PRIMARY KEY,
  org_id      VARCHAR(32)  NOT NULL,
  asset_id    VARCHAR(40)  NOT NULL,
  task_id     VARCHAR(48)  NOT NULL,
  status      VARCHAR(12)  NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
  attempts    INT          NOT NULL DEFAULT 0,
  stats       JSONB,
  error       TEXT,
  created_at  TIMESTAMPTZ  NOT NULL,
  updated_at  TIMESTAMPTZ  NOT NULL,
  UNIQUE (org_id, asset_id, task_id)
);

-- ---------- 交叉印证（第 3 章） ----------
CREATE TABLE biz_corroboration_ruleset (
  id          VARCHAR(40)  PRIMARY KEY,
  org_id      VARCHAR(32)  NOT NULL,
  version     INT          NOT NULL,
  config      JSONB        NOT NULL,
  status      VARCHAR(24)  NOT NULL CHECK (status IN ('DRAFT', 'PENDING_APPROVAL', 'PUBLISHED', 'RETIRED')),
  created_by  VARCHAR(48)  NOT NULL,
  updated_at  TIMESTAMPTZ  NOT NULL,
  row_version INT          NOT NULL DEFAULT 1,
  UNIQUE (org_id, version)
);
CREATE TABLE biz_corroboration (
  id                    VARCHAR(40)   PRIMARY KEY,
  org_id                VARCHAR(32)   NOT NULL,
  object_type           VARCHAR(16)   NOT NULL CHECK (object_type IN ('relation', 'entity')),
  object_id             VARCHAR(40)   NOT NULL,
  ruleset_version       INT           NOT NULL,
  strength              VARCHAR(8)    NOT NULL CHECK (strength IN ('weak', 'mid', 'strong')),
  weighted_score        REAL          NOT NULL,
  dimensions            JSONB         NOT NULL,
  missing_dimensions    TEXT[]        NOT NULL,
  suggested_credibility CHAR(1),
  evidence_ids          VARCHAR(40)[] NOT NULL,
  narrative             TEXT,
  version               INT           NOT NULL DEFAULT 1,
  updated_at            TIMESTAMPTZ   NOT NULL,
  UNIQUE (org_id, object_type, object_id)
);
CREATE TABLE biz_corroboration_history (LIKE biz_corroboration);
ALTER TABLE biz_corroboration_history ADD PRIMARY KEY (id, version);

-- ---------- 告警（第 4 章） ----------
CREATE TABLE biz_alert_rule (
  id                    VARCHAR(40)  NOT NULL,
  org_id                VARCHAR(32)  NOT NULL,
  version               INT          NOT NULL,
  type                  VARCHAR(24)  NOT NULL CHECK (type IN ('content', 'geofence', 'track_anomaly', 'corroboration')),
  name                  VARCHAR(128) NOT NULL,
  definition            JSONB        NOT NULL,
  status                VARCHAR(24)  NOT NULL CHECK (status IN ('DRAFT', 'PENDING_APPROVAL', 'PUBLISHED', 'DISABLED', 'RETIRED')),
  hit_count             BIGINT       NOT NULL DEFAULT 0,
  false_positive_count  BIGINT       NOT NULL DEFAULT 0,
  created_by            VARCHAR(48)  NOT NULL,
  updated_at            TIMESTAMPTZ  NOT NULL,
  row_version           INT          NOT NULL DEFAULT 1,
  PRIMARY KEY (id, version)
);
CREATE UNIQUE INDEX ux_rule_published ON biz_alert_rule (id) WHERE status = 'PUBLISHED';
CREATE UNIQUE INDEX ux_rule_draft ON biz_alert_rule (id) WHERE status IN ('DRAFT', 'PENDING_APPROVAL');

CREATE TABLE biz_alert (
  id            VARCHAR(40)  PRIMARY KEY,
  org_id        VARCHAR(32)  NOT NULL,
  rule_id       VARCHAR(40)  NOT NULL,
  rule_version  INT          NOT NULL,
  fingerprint   CHAR(64)     NOT NULL,
  severity      VARCHAR(12)  NOT NULL CHECK (severity IN ('low', 'medium', 'high', 'critical')),
  status        VARCHAR(20)  NOT NULL,
  title         TEXT         NOT NULL,
  subject       JSONB        NOT NULL,
  hit_count     INT          NOT NULL DEFAULT 1,
  assignee_id   VARCHAR(48),
  sla_due_at    TIMESTAMPTZ,
  sla_notified  BOOLEAN      NOT NULL DEFAULT false,
  first_hit_at  TIMESTAMPTZ  NOT NULL,
  last_hit_at   TIMESTAMPTZ  NOT NULL,
  closed_at     TIMESTAMPTZ,
  pending_approval VARCHAR(40),
  version       INT          NOT NULL DEFAULT 1
);
CREATE INDEX ix_alert_open ON biz_alert (org_id, status, severity) WHERE status <> 'CLOSED';
CREATE INDEX ix_alert_fp ON biz_alert (org_id, fingerprint, last_hit_at DESC);
CREATE INDEX ix_alert_sla ON biz_alert (sla_due_at) WHERE status = 'NEW' AND NOT sla_notified;
CREATE TABLE biz_alert_hit (
  id        VARCHAR(40)  PRIMARY KEY,
  org_id    VARCHAR(32)  NOT NULL,
  alert_id  VARCHAR(40)  NOT NULL REFERENCES biz_alert(id),
  hit_at    TIMESTAMPTZ  NOT NULL,
  evidence  JSONB        NOT NULL
);
CREATE INDEX ix_alert_hit ON biz_alert_hit (alert_id, hit_at);
CREATE TABLE biz_alert_event (
  id           VARCHAR(40)  PRIMARY KEY,
  org_id       VARCHAR(32)  NOT NULL,
  alert_id     VARCHAR(40)  NOT NULL REFERENCES biz_alert(id),
  from_status  VARCHAR(20),
  to_status    VARCHAR(20)  NOT NULL,
  actor_id     VARCHAR(48)  NOT NULL,
  reason       TEXT         NOT NULL,
  at           TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_alert_event ON biz_alert_event (alert_id, at);

-- 航迹规则的窗口计数（按组织、规则、航迹）
CREATE TABLE biz_track_state (
  org_id        VARCHAR(32)  NOT NULL,
  rule_id       VARCHAR(40)  NOT NULL,
  track_key     VARCHAR(32)  NOT NULL,
  window_start  TIMESTAMPTZ  NOT NULL,
  hits          INT          NOT NULL,
  updated_at    TIMESTAMPTZ  NOT NULL,
  PRIMARY KEY (org_id, rule_id, track_key)
);
-- 每条航迹最后一个点（公共数据，不分组织），用于计算间隔、爬升率、转向
CREATE TABLE biz_track_last (
  track_key    VARCHAR(32)  PRIMARY KEY,
  ts           TIMESTAMPTZ  NOT NULL,
  lat          DOUBLE PRECISION NOT NULL,
  lng          DOUBLE PRECISION NOT NULL,
  altitude_ft  INT,
  speed_kt     DOUBLE PRECISION,
  heading_deg  DOUBLE PRECISION
);

-- ---------- 研判结论的业务状态（结论本身存在数据/知识服务） ----------
CREATE TABLE biz_assessment_flag (
  org_id           VARCHAR(32)  NOT NULL,
  assessment_id    VARCHAR(40)  NOT NULL,
  basis_changed    BOOLEAN      NOT NULL DEFAULT false,
  changed_objects  JSONB,
  promoting        BOOLEAN      NOT NULL DEFAULT false,
  updated_at       TIMESTAMPTZ  NOT NULL,
  PRIMARY KEY (org_id, assessment_id)
);

-- ---------- 报告（第 6 章） ----------
CREATE TABLE biz_report_template (
  id          VARCHAR(40)  PRIMARY KEY,
  org_id      VARCHAR(32)  NOT NULL,             -- PUBLIC = 平台默认模板
  name        VARCHAR(128) NOT NULL,
  sections    JSONB        NOT NULL,
  updated_at  TIMESTAMPTZ  NOT NULL,
  version     INT          NOT NULL DEFAULT 1
);
CREATE TABLE biz_report (
  id              VARCHAR(40)  PRIMARY KEY,
  org_id          VARCHAR(32)  NOT NULL,
  template_id     VARCHAR(40),
  title           TEXT         NOT NULL,
  classification  VARCHAR(16)  NOT NULL,
  status          VARCHAR(16)  NOT NULL CHECK (status IN ('DRAFT', 'IN_REVIEW', 'APPROVED', 'PUBLISHED', 'REVOKED', 'ARCHIVED')),
  author_id       VARCHAR(48)  NOT NULL,
  body            JSONB        NOT NULL,
  published_at    TIMESTAMPTZ,
  published_by    VARCHAR(48),
  revoked_reason  TEXT,
  created_at      TIMESTAMPTZ  NOT NULL,
  updated_at      TIMESTAMPTZ  NOT NULL,
  version         INT          NOT NULL DEFAULT 1
);
CREATE INDEX ix_report_org ON biz_report (org_id, status, updated_at DESC);
CREATE TABLE biz_report_snapshot (
  report_id     VARCHAR(40)  PRIMARY KEY REFERENCES biz_report(id),
  org_id        VARCHAR(32)  NOT NULL,
  title         TEXT         NOT NULL,
  classification VARCHAR(16) NOT NULL,
  body          JSONB        NOT NULL,
  ref_contents  JSONB        NOT NULL,
  pdf           BYTEA        NOT NULL,
  pdf_sha256    CHAR(64)     NOT NULL,
  created_at    TIMESTAMPTZ  NOT NULL
);

-- ---------- 公共图谱错误报告（行属于 PUBLIC，由组织账号经函数提交） ----------
CREATE TABLE biz_public_issue (
  id             VARCHAR(40)  PRIMARY KEY,
  org_id         VARCHAR(32)  NOT NULL CHECK (org_id = 'PUBLIC'),
  reporter_org   VARCHAR(32)  NOT NULL,
  reporter_id    VARCHAR(48)  NOT NULL,
  object_type    VARCHAR(16)  NOT NULL CHECK (object_type IN ('entity', 'relation')),
  object_id      VARCHAR(40)  NOT NULL,
  object_name    VARCHAR(256) NOT NULL,
  description    TEXT         NOT NULL,
  status         VARCHAR(16)  NOT NULL CHECK (status IN ('OPEN', 'RESOLVED', 'DISMISSED')),
  resolution     TEXT,
  handled_by     VARCHAR(48),
  created_at     TIMESTAMPTZ  NOT NULL,
  updated_at     TIMESTAMPTZ  NOT NULL
);

-- ---------- 行级安全 ----------
CREATE FUNCTION pg_temp.biz_org_rls(t text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
  EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
  EXECUTE format($p$CREATE POLICY %1$s_org_select ON %1$I FOR SELECT USING (org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_insert ON %1$I FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_update ON %1$I FOR UPDATE USING (org_id = current_setting('app.org_id', true)) WITH CHECK (org_id = current_setting('app.org_id', true))$p$, t);
  EXECUTE format($p$CREATE POLICY %1$s_org_delete ON %1$I FOR DELETE USING (org_id = current_setting('app.org_id', true))$p$, t);
END $$;
SELECT pg_temp.biz_org_rls(t) FROM unnest(ARRAY['biz_process_def', 'biz_approval', 'biz_approval_task', 'biz_approval_action',
  'biz_outbound', 'biz_watchlist', 'biz_watchlist_item', 'biz_merge_suggestion', 'biz_identity', 'biz_fusion',
  'biz_corroboration_ruleset', 'biz_corroboration', 'biz_corroboration_history', 'biz_alert_rule', 'biz_alert',
  'biz_alert_hit', 'biz_alert_event', 'biz_track_state', 'biz_assessment_flag', 'biz_report', 'biz_report_snapshot',
  'biz_public_issue']) AS t;

-- 报告模板：各组织还能读到平台默认模板（PUBLIC）
ALTER TABLE biz_report_template ENABLE ROW LEVEL SECURITY;
ALTER TABLE biz_report_template FORCE ROW LEVEL SECURITY;
CREATE POLICY tpl_select ON biz_report_template FOR SELECT
  USING (org_id = current_setting('app.org_id', true) OR org_id = 'PUBLIC');
CREATE POLICY tpl_insert ON biz_report_template FOR INSERT WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY tpl_update ON biz_report_template FOR UPDATE USING (org_id = current_setting('app.org_id', true))
  WITH CHECK (org_id = current_setting('app.org_id', true));
CREATE POLICY tpl_delete ON biz_report_template FOR DELETE USING (org_id = current_setting('app.org_id', true));

-- ---------- 受控的跨组织操作（SECURITY DEFINER，只返回最少字段） ----------
CREATE FUNCTION biz_due_outbound(now_ts timestamptz, max_rows int) RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT id, org_id FROM biz_outbound WHERE status = 'PENDING' AND next_attempt_at <= now_ts
  ORDER BY next_attempt_at LIMIT max_rows
$$;

CREATE FUNCTION biz_overdue_tasks(now_ts timestamptz, max_rows int) RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT id, org_id FROM biz_approval_task WHERE status = 'OPEN' AND NOT overdue_sent AND due_at <= now_ts
  ORDER BY due_at LIMIT max_rows
$$;

CREATE FUNCTION biz_sla_due(now_ts timestamptz, max_rows int) RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT id, org_id FROM biz_alert WHERE status = 'NEW' AND NOT sla_notified AND sla_due_at <= now_ts
  ORDER BY sla_due_at LIMIT max_rows
$$;

-- 关注范围索引（公共素材的提醒：哪些组织关注了这些对象）
CREATE FUNCTION biz_watch_items() RETURNS TABLE (org_id varchar, kind varchar, value text, area jsonb)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT i.org_id, i.kind, i.value, i.area FROM biz_watchlist_item i
  JOIN biz_watchlist w ON w.id = i.watchlist_id AND w.status = 'ACTIVE'
$$;

-- 已发布的航迹规则（航迹是公共数据，规则属于各组织）
CREATE FUNCTION biz_track_rules() RETURNS TABLE (org_id varchar, id varchar, version int, type varchar, definition jsonb)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT org_id, id, version, type, definition FROM biz_alert_rule
  WHERE status = 'PUBLISHED' AND type IN ('geofence', 'track_anomaly')
$$;

-- 组织账号提交公共对象错误报告：报告行属于 PUBLIC，提交人看不到其他组织的报告
CREATE FUNCTION biz_report_public_issue(p_id varchar, p_reporter_org varchar, p_reporter varchar, p_type varchar,
                                        p_object varchar, p_name varchar, p_desc text, p_now timestamptz) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
BEGIN
  IF p_reporter_org IS DISTINCT FROM current_setting('app.org_id', true) THEN
    RAISE EXCEPTION 'reporter org mismatch' USING ERRCODE = 'insufficient_privilege';
  END IF;
  INSERT INTO biz_public_issue (id, org_id, reporter_org, reporter_id, object_type, object_id, object_name, description,
                                status, created_at, updated_at)
  VALUES (p_id, 'PUBLIC', p_reporter_org, p_reporter, p_type, p_object, p_name, p_desc, 'OPEN', p_now, p_now);
END $$;

REVOKE ALL ON FUNCTION biz_due_outbound(timestamptz, int), biz_overdue_tasks(timestamptz, int), biz_sla_due(timestamptz, int),
  biz_watch_items(), biz_track_rules(),
  biz_report_public_issue(varchar, varchar, varchar, varchar, varchar, varchar, text, timestamptz) FROM PUBLIC;

-- ---------- 预置数据 ----------
-- 审批流程模板：节点按顺序；mode = ANY（或签）/ ALL（会签）；timeout_hours 到期发出超时提醒
INSERT INTO biz_process_template (biz_type, mandatory, enabled, nodes, version, updated_by, updated_at) VALUES
  ('report_publish', true, true, '[{"name":"审核员审核","role_code":"REVIEWER","mode":"ANY","timeout_hours":24}]', 1, 'system', now()),
  ('assessment_verify', true, true, '[{"name":"审核员确认","role_code":"REVIEWER","mode":"ANY","timeout_hours":24}]', 1, 'system', now()),
  ('relation_verify', true, true, '[{"name":"审核员确认","role_code":"REVIEWER","mode":"ANY","timeout_hours":24}]', 1, 'system', now()),
  ('entity_merge', true, true, '[{"name":"审核员确认","role_code":"REVIEWER","mode":"ANY","timeout_hours":24}]', 1, 'system', now()),
  ('alert_rule_publish', true, true, '[{"name":"组织管理员审批","role_code":"ORG_ADMIN","mode":"ANY","timeout_hours":48}]', 1, 'system', now()),
  ('corroboration_ruleset_publish', true, true, '[{"name":"组织管理员审批","role_code":"ORG_ADMIN","mode":"ANY","timeout_hours":48}]', 1, 'system', now()),
  ('report_cross_org', true, true, '[{"name":"组织管理员审批","role_code":"ORG_ADMIN","mode":"ANY","timeout_hours":24}]', 1, 'system', now()),
  ('alert_escalate', false, false, '[{"name":"审核员审批","role_code":"REVIEWER","mode":"ANY","timeout_hours":4}]', 1, 'system', now()),
  ('alert_close', false, false, '[{"name":"审核员审批","role_code":"REVIEWER","mode":"ANY","timeout_hours":4}]', 1, 'system', now()),
  ('ontology_publish', true, true, '[{"name":"另一名公共数据管理员审批","role_code":"PUBLIC_CURATOR","mode":"ANY","timeout_hours":72}]', 1, 'system', now());

-- 平台默认报告模板（行属于 PUBLIC：迁移时设置组织上下文，行级安全对表所有者同样生效）
SELECT set_config('app.org_id', 'PUBLIC', true);
INSERT INTO biz_report_template (id, org_id, name, sections, updated_at) VALUES
  ('TPL-DEFAULT', 'PUBLIC', '情报研判报告', '[{"key":"summary","title":"摘要"},{"key":"findings","title":"研判结论"},{"key":"evidence","title":"依据"},{"key":"assessment","title":"评估与建议"}]', now());
SELECT set_config('app.org_id', '', true);

-- 本体第 1 版
INSERT INTO bo_ontology (version, status, content, note, created_by, updated_at, published_at) VALUES (1, 'PUBLISHED', '{
  "entity_types": [
    {"code": "platform", "names": {"zh": "平台", "en": "Platform", "ar": "منصة"}, "abstract": true, "extractable": false, "properties": []},
    {"code": "vessel", "parent": "platform", "names": {"zh": "船舶", "en": "Vessel", "ar": "سفينة"}, "aliases": ["ship", "boat"],
     "description": "ship or boat", "extractable": true,
     "properties": [
       {"code": "mmsi", "names": {"zh": "MMSI", "en": "MMSI", "ar": "MMSI"}, "data_type": "IDENTIFIER", "strong_identifier": true, "pattern": "[0-9]{9}"},
       {"code": "imo", "names": {"zh": "IMO 编号", "en": "IMO number", "ar": "رقم IMO"}, "data_type": "IDENTIFIER", "strong_identifier": true, "pattern": "(IMO)?[0-9]{7}"},
       {"code": "callsign", "names": {"zh": "呼号", "en": "Call sign", "ar": "رمز النداء"}, "data_type": "IDENTIFIER", "strong_identifier": true}]},
    {"code": "warship", "parent": "vessel", "names": {"zh": "军舰", "en": "Warship", "ar": "سفينة حربية"}, "extractable": true, "properties": []},
    {"code": "aircraft", "parent": "platform", "names": {"zh": "航空器", "en": "Aircraft", "ar": "طائرة"}, "aliases": ["plane"], "extractable": true,
     "properties": [
       {"code": "icao24", "names": {"zh": "ICAO24 地址", "en": "ICAO24 address", "ar": "عنوان ICAO24"}, "data_type": "IDENTIFIER", "strong_identifier": true, "pattern": "[0-9A-F]{6}"},
       {"code": "callsign", "names": {"zh": "呼号", "en": "Call sign", "ar": "رمز النداء"}, "data_type": "IDENTIFIER", "strong_identifier": true},
       {"code": "registration", "names": {"zh": "注册号", "en": "Registration", "ar": "رقم التسجيل"}, "data_type": "IDENTIFIER", "strong_identifier": true}]},
    {"code": "uav", "parent": "aircraft", "names": {"zh": "无人机", "en": "UAV", "ar": "طائرة مسيرة"}, "aliases": ["drone"], "extractable": true, "properties": []},
    {"code": "vehicle", "parent": "platform", "names": {"zh": "车辆", "en": "Vehicle", "ar": "مركبة"}, "extractable": true, "properties": []},
    {"code": "person", "names": {"zh": "人员", "en": "Person", "ar": "شخص"}, "extractable": true, "properties": []},
    {"code": "organization", "names": {"zh": "组织机构", "en": "Organization", "ar": "منظمة"}, "aliases": ["org"], "extractable": true, "properties": []},
    {"code": "unit", "parent": "organization", "names": {"zh": "部队单位", "en": "Military unit", "ar": "وحدة عسكرية"}, "extractable": true, "properties": []},
    {"code": "location", "names": {"zh": "地点", "en": "Location", "ar": "موقع"}, "extractable": true,
     "properties": [{"code": "coordinates", "names": {"zh": "坐标", "en": "Coordinates", "ar": "إحداثيات"}, "data_type": "COORD"}]},
    {"code": "facility", "parent": "location", "names": {"zh": "设施", "en": "Facility", "ar": "منشأة"}, "aliases": ["base", "airport", "port"], "extractable": true, "properties": []},
    {"code": "event", "names": {"zh": "事件", "en": "Event", "ar": "حدث"}, "extractable": true,
     "properties": [{"code": "occurred_on", "names": {"zh": "发生日期", "en": "Date", "ar": "التاريخ"}, "data_type": "DATE"}]}
  ],
  "relation_types": [
    {"code": "operated_by", "names": {"zh": "由…操作", "en": "operated by", "ar": "تشغلها"}, "subject_types": ["platform"], "object_types": ["organization"], "symmetric": false, "temporal": true},
    {"code": "subordinate_of", "names": {"zh": "隶属", "en": "subordinate of", "ar": "تابع لـ"}, "inverse_code": "commands", "subject_types": ["organization", "person"], "object_types": ["organization"], "symmetric": false, "temporal": true},
    {"code": "member_of", "names": {"zh": "成员", "en": "member of", "ar": "عضو في"}, "subject_types": ["person"], "object_types": ["organization"], "symmetric": false, "temporal": true},
    {"code": "located_at", "names": {"zh": "位于", "en": "located at", "ar": "موجود في"}, "subject_types": ["platform", "person", "organization", "event"], "object_types": ["location"], "symmetric": false, "temporal": true},
    {"code": "communicates_with", "names": {"zh": "通联", "en": "communicates with", "ar": "يتواصل مع"}, "subject_types": ["person", "organization", "platform"], "object_types": ["person", "organization", "platform"], "symmetric": true, "temporal": true},
    {"code": "involved_in", "names": {"zh": "参与", "en": "involved in", "ar": "مشارك في"}, "subject_types": ["platform", "person", "organization"], "object_types": ["event"], "symmetric": false, "temporal": false}
  ],
  "method_tags": [
    {"code": "prepare_launch", "names": {"zh": "准备发射", "en": "preparing launch", "ar": "التحضير للإطلاق"}},
    {"code": "transit", "names": {"zh": "过境", "en": "transit", "ar": "عبور"}},
    {"code": "surveillance", "names": {"zh": "侦察监视", "en": "surveillance", "ar": "مراقبة"}}
  ]
}', '初始版本', 'system', now(), now());

-- ---------- 授权 ----------
GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO ${app_role};
REVOKE UPDATE, DELETE ON biz_approval_action, biz_alert_event, biz_alert_hit, biz_corroboration_history FROM ${app_role};
GRANT USAGE, SELECT ON SEQUENCE sdk_outbox_id_seq TO ${app_role};
GRANT EXECUTE ON FUNCTION biz_due_outbound(timestamptz, int), biz_overdue_tasks(timestamptz, int), biz_sla_due(timestamptz, int),
  biz_watch_items(), biz_track_rules(),
  biz_report_public_issue(varchar, varchar, varchar, varchar, varchar, varchar, text, timestamptz) TO ${app_role};
