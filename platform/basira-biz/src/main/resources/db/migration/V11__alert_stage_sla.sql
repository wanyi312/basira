-- 阶段 1 第 1-12 项（评审 Z51、Z52 系统内部分）：告警时限按状态计算、重复提醒；升级要有接手对象。
--   sla_stage：ACK（等待认领：新建、重新打开）、HANDLE（等待处置：已认领、调查中）、ESCALATED（等待升级对象接手）
--   sla_next_at：下一次超时提醒的时间；到期后按间隔重复，达到次数上限后为空
--   escalated_to：升级对象（角色代码或账号 ID）
ALTER TABLE biz_alert ADD COLUMN sla_stage VARCHAR(12);
ALTER TABLE biz_alert ADD COLUMN sla_reminders INT NOT NULL DEFAULT 0;
ALTER TABLE biz_alert ADD COLUMN sla_next_at TIMESTAMPTZ;
ALTER TABLE biz_alert ADD COLUMN escalated_to VARCHAR(64);

UPDATE biz_alert SET sla_stage = 'ACK', sla_next_at = CASE WHEN sla_notified THEN NULL ELSE sla_due_at END,
  sla_reminders = CASE WHEN sla_notified THEN 1 ELSE 0 END
WHERE status IN ('NEW', 'REOPENED');

DROP INDEX IF EXISTS ix_alert_sla;
CREATE INDEX ix_alert_sla_next ON biz_alert (sla_next_at) WHERE sla_next_at IS NOT NULL;

CREATE OR REPLACE FUNCTION biz_sla_due(now_ts timestamptz, max_rows int) RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT id, org_id FROM biz_alert
  WHERE sla_next_at IS NOT NULL AND sla_next_at <= now_ts
    AND status IN ('NEW', 'REOPENED', 'ACKNOWLEDGED', 'INVESTIGATING', 'ESCALATED')
  ORDER BY sla_next_at LIMIT max_rows
$$;
