-- 研判结论到期（待确认问题第 10 项：有效期 90 天，到期前 7 天提醒作者，到期自动标记为过期）
ALTER TABLE gr_assessment ADD COLUMN expiry_notified_at TIMESTAMPTZ;
CREATE INDEX ix_assessment_valid_until ON gr_assessment (valid_until)
  WHERE state IN ('pending_confirmation', 'analyst_confirmed', 'verified');

-- 需要处理的结论：只返回 ID 和组织，由应用在各自组织下处理（与 da_expired_uploads 相同）
--   kind = 'expired'：valid_until 已到
--   kind = 'expiring'：valid_until 在 remind_before 之前，且尚未提醒
CREATE FUNCTION da_assessments_due(kind text, now_at timestamptz, remind_before timestamptz, max_rows int)
  RETURNS TABLE (id varchar, org_id varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT a.id, a.org_id FROM gr_assessment a
  WHERE a.state IN ('pending_confirmation', 'analyst_confirmed', 'verified')
    AND a.valid_until IS NOT NULL
    AND CASE kind
          WHEN 'expired' THEN a.valid_until <= now_at
          WHEN 'expiring' THEN a.valid_until > now_at AND a.valid_until <= remind_before AND a.expiry_notified_at IS NULL
          ELSE false
        END
  ORDER BY a.valid_until LIMIT max_rows
$$;
REVOKE ALL ON FUNCTION da_assessments_due(text, timestamptz, timestamptz, int) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION da_assessments_due(text, timestamptz, timestamptz, int) TO ${app_role};
