-- 阶段 2 第 2-8 项（评审 Z48、R5-P05）：观测时间按证据的素材时间维护。
-- 之前融合从不写 first_seen/last_seen，时间过滤落到入库时间。这里按现有有效证据补齐一次，之后由写证据时维护。

UPDATE gr_relation r SET first_seen = least(coalesce(r.first_seen, s.lo), s.lo), last_seen = greatest(coalesce(r.last_seen, s.hi), s.hi)
FROM (SELECT relation_id, min(captured_at) AS lo, max(captured_at) AS hi FROM gr_evidence
      WHERE relation_id IS NOT NULL AND voided_at IS NULL GROUP BY relation_id) s
WHERE s.relation_id = r.id;

UPDATE gr_entity e SET first_seen = least(coalesce(e.first_seen, s.lo), s.lo), last_seen = greatest(coalesce(e.last_seen, s.hi), s.hi)
FROM (SELECT id, min(lo) AS lo, max(hi) AS hi FROM (
        SELECT entity_id AS id, captured_at AS lo, captured_at AS hi FROM gr_evidence WHERE entity_id IS NOT NULL AND voided_at IS NULL
        UNION ALL SELECT r.source_entity_id, ev.captured_at, ev.captured_at FROM gr_evidence ev JOIN gr_relation r ON r.id = ev.relation_id WHERE ev.voided_at IS NULL
        UNION ALL SELECT r.target_entity_id, ev.captured_at, ev.captured_at FROM gr_evidence ev JOIN gr_relation r ON r.id = ev.relation_id WHERE ev.voided_at IS NULL
      ) x GROUP BY id) s
WHERE s.id = e.id;
