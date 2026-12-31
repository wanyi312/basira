-- 知识库（数据知识服务详细设计第 9 章）：上传的资料和签发的报告切分为段落，关键词 + 向量混合检索，供智能问答引用。
CREATE TABLE kb_document (
  id              VARCHAR(40)  PRIMARY KEY,
  org_id          VARCHAR(32)  NOT NULL,
  source_type     VARCHAR(16)  NOT NULL CHECK (source_type IN ('UPLOAD', 'REPORT')),
  source_id       VARCHAR(64),
  title           VARCHAR(300) NOT NULL,
  classification  VARCHAR(32),
  language        VARCHAR(16),
  tags            TEXT[]       NOT NULL DEFAULT '{}',
  status          VARCHAR(16)  NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED')),
  chunks          INT          NOT NULL DEFAULT 0,
  chars           INT          NOT NULL DEFAULT 0,
  created_by      VARCHAR(40)  NOT NULL,
  created_at      TIMESTAMPTZ  NOT NULL,
  updated_at      TIMESTAMPTZ  NOT NULL,
  disabled_reason VARCHAR(200),
  version         INT          NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX ux_kb_document_source ON kb_document (org_id, source_type, source_id) WHERE source_id IS NOT NULL;
CREATE INDEX ix_kb_document_org ON kb_document (org_id, created_at DESC);

CREATE TABLE kb_chunk (
  id           VARCHAR(40)  PRIMARY KEY,
  org_id       VARCHAR(32)  NOT NULL,
  document_id  VARCHAR(40)  NOT NULL REFERENCES kb_document(id) ON DELETE CASCADE,
  ord          INT          NOT NULL,
  heading      VARCHAR(300),
  text         TEXT         NOT NULL,
  embedded_at  TIMESTAMPTZ,
  embed_attempts INT        NOT NULL DEFAULT 0,
  UNIQUE (document_id, ord)
);
CREATE INDEX ix_kb_chunk_pending ON kb_chunk (id) WHERE embedded_at IS NULL;

-- 已归档的组织：只读，不再写入，检索投影已删除
CREATE TABLE da_org_state (
  org_id       VARCHAR(32)  PRIMARY KEY,
  status       VARCHAR(16)  NOT NULL CHECK (status IN ('ARCHIVED')),
  changed_at   TIMESTAMPTZ  NOT NULL
);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['kb_document', 'kb_chunk'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY %1$s_org_select ON %1$I FOR SELECT USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true) OR (org_id = 'PUBLIC' AND coalesce(current_setting('app.org_id', true), '') <> ''))$p$, t);
    EXECUTE format($p$CREATE POLICY %1$s_org_insert ON %1$I FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
    EXECUTE format($p$CREATE POLICY %1$s_org_update ON %1$I FOR UPDATE USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true)) WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
    EXECUTE format($p$CREATE POLICY %1$s_org_delete ON %1$I FOR DELETE USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))$p$, t);
  END LOOP;
END $$;

-- 待生成向量的段落（跨组织，只返回生成向量所需的字段）；推迟重试，避免多实例重复领取
CREATE FUNCTION kb_embedding_claim(max_rows int)
  RETURNS TABLE (id varchar, org_id varchar, text text)
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public AS $$
  UPDATE kb_chunk c SET embed_attempts = c.embed_attempts + 1
  WHERE c.id IN (SELECT k.id FROM kb_chunk k JOIN kb_document d ON d.id = k.document_id
                 WHERE k.embedded_at IS NULL AND k.embed_attempts < 5 AND d.status = 'ACTIVE'
                 ORDER BY k.embed_attempts, k.id LIMIT max_rows FOR UPDATE OF k SKIP LOCKED)
  RETURNING c.id, c.org_id, c.text
$$;

GRANT SELECT, INSERT, UPDATE, DELETE ON kb_document, kb_chunk TO ${app_role};
GRANT SELECT, INSERT, UPDATE ON da_org_state TO ${app_role};
