-- 阶段 1 第 1-10 项（评审 Z33、Z34）

-- 依据指纹巡检：上一次因“证据集合、状态、层级变化”发出依据变化事件时的变化指纹，避免同一变化重复通知
ALTER TABLE gr_assessment ADD COLUMN basis_alert_fp VARCHAR(64);

-- 有效的研判结论（跨组织列出 ID，供巡检在各自组织的上下文中逐条检查；不返回内容）
CREATE FUNCTION da_assessments_active(after_id varchar, max_rows int)
  RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT a.id, a.org_id FROM gr_assessment a
  WHERE a.state IN ('pending_confirmation', 'analyst_confirmed', 'verified') AND a.id > coalesce(after_id, '')
  ORDER BY a.id LIMIT max_rows
$$;
REVOKE ALL ON FUNCTION da_assessments_active(varchar, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION da_assessments_active(varchar, int) TO ${app_role};

-- 证据全部作废、作废已超过宽限期的系统发现候选关系（重新处理后，新结果的融合在宽限期内会把证据补回来）。
-- 公共图谱不自动撤销：公共图谱的变化由公共图谱维护员决定（2026-12-26 公共图谱有 834 条因重新处理证据归零的关系，留待维护员处理）
CREATE FUNCTION da_orphan_relations(void_before timestamptz, max_rows int)
  RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT r.id, r.org_id FROM gr_relation r
  WHERE r.tier = 'CANDIDATE' AND r.state = 'system_discovered' AND r.org_id <> 'PUBLIC'
    AND EXISTS (SELECT 1 FROM gr_evidence e WHERE e.relation_id = r.id AND e.voided_at IS NOT NULL)
    AND NOT EXISTS (SELECT 1 FROM gr_evidence e WHERE e.relation_id = r.id AND e.voided_at IS NULL)
    AND (SELECT max(e.voided_at) FROM gr_evidence e WHERE e.relation_id = r.id) < void_before
  ORDER BY r.id LIMIT max_rows
$$;
REVOKE ALL ON FUNCTION da_orphan_relations(timestamptz, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION da_orphan_relations(timestamptz, int) TO ${app_role};

CREATE INDEX IF NOT EXISTS ix_evidence_voided ON gr_evidence (voided_at) WHERE voided_at IS NOT NULL;
