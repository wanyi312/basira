-- 审批的执行状态（评审 Z26）：审批通过后由后台执行的动作（提升、合并、拆分、素材纠正）与审批单关联；
-- 全部执行完为 DONE，有一个失败为 FAILED（并通知提交人和审批人）。没有后台动作的审批为 NULL。
ALTER TABLE biz_outbound ADD COLUMN approval_id VARCHAR(40);
CREATE INDEX ix_outbound_approval ON biz_outbound (approval_id) WHERE approval_id IS NOT NULL;

ALTER TABLE biz_approval
  ADD COLUMN effect_status VARCHAR(12) CHECK (effect_status IN ('PENDING', 'DONE', 'FAILED')),
  ADD COLUMN effect_error TEXT,
  ADD COLUMN effect_updated_at TIMESTAMPTZ;

-- 已有任务：载荷里带审批单号的（提升、合并）补上关联和状态
UPDATE biz_outbound SET approval_id = payload->>'approval_id'
WHERE approval_id IS NULL AND payload ? 'approval_id' AND length(payload->>'approval_id') <= 40;

UPDATE biz_approval a SET
  effect_status = CASE WHEN bool_or_failed THEN 'FAILED' WHEN bool_and_done THEN 'DONE' ELSE 'PENDING' END,
  effect_error = last_failed_error,
  effect_updated_at = now()
FROM (SELECT approval_id,
             bool_or(status = 'FAILED') AS bool_or_failed,
             bool_and(status = 'DONE') AS bool_and_done,
             max(last_error) FILTER (WHERE status = 'FAILED') AS last_failed_error
      FROM biz_outbound WHERE approval_id IS NOT NULL GROUP BY approval_id) o
WHERE a.id = o.approval_id;
