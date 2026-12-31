-- 评审 Z38（阶段 1 第 1-17 项）：关系证据的片段是否逐字出自原文。由数据服务写入时核对，不采信调用方的说法。
--   da_assertion.snippet_verified：片段是该分段原文的子串；snippet_start/end：片段在原文中的位置（模型引擎定位）
--   gr_evidence.snippet_verified：来自断言的证据沿用断言的核对结果（片段与断言一致时）；实体证据、手工证据为空（不适用）
ALTER TABLE da_assertion ADD COLUMN snippet_start INT;
ALTER TABLE da_assertion ADD COLUMN snippet_end INT;
ALTER TABLE da_assertion ADD COLUMN snippet_verified BOOLEAN;
ALTER TABLE gr_evidence ADD COLUMN snippet_verified BOOLEAN;

-- 已有数据：按同样的规则补核对（旧的片段由模型给出，未经核对）
UPDATE da_assertion a SET snippet_verified = (a.snippet IS NOT NULL AND s.text IS NOT NULL AND strpos(s.text, a.snippet) > 0),
  snippet_start = CASE WHEN a.snippet IS NOT NULL AND strpos(s.text, a.snippet) > 0 THEN strpos(s.text, a.snippet) - 1 END,
  snippet_end = CASE WHEN a.snippet IS NOT NULL AND strpos(s.text, a.snippet) > 0 THEN strpos(s.text, a.snippet) - 1 + length(a.snippet) END
FROM da_segment s WHERE s.id = a.segment_id;
UPDATE da_assertion SET snippet_verified = false WHERE snippet_verified IS NULL AND snippet IS NOT NULL;
UPDATE gr_evidence e SET snippet_verified = (a.snippet_verified AND e.snippet IS NOT DISTINCT FROM a.snippet)
FROM da_assertion a WHERE a.id = e.assertion_id;
