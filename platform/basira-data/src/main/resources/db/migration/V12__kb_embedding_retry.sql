-- 段落向量的重试：按次数退避（30 秒起，每次加倍，最长 6 小时，最多 8 次）。
-- 模型引擎整体不可用（无提供方、熔断、超时）时由 kb_embedding_release 退回本次领取，不计次数，1 分钟后再试。
ALTER TABLE kb_chunk ADD COLUMN embed_retry_at TIMESTAMPTZ;

CREATE OR REPLACE FUNCTION kb_embedding_claim(max_rows int)
  RETURNS TABLE (id varchar, org_id varchar, text text)
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public AS $$
  UPDATE kb_chunk c SET embed_attempts = c.embed_attempts + 1,
         embed_retry_at = now() + least(interval '30 seconds' * power(2, c.embed_attempts), interval '6 hours')
  WHERE c.id IN (SELECT k.id FROM kb_chunk k JOIN kb_document d ON d.id = k.document_id
                 WHERE k.embedded_at IS NULL AND k.embed_attempts < 8 AND d.status = 'ACTIVE'
                   AND (k.embed_retry_at IS NULL OR k.embed_retry_at <= now())
                 ORDER BY k.embed_attempts, k.id LIMIT max_rows FOR UPDATE OF k SKIP LOCKED)
  RETURNING c.id, c.org_id, c.text
$$;

CREATE FUNCTION kb_embedding_release(ids varchar[])
  RETURNS void
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public AS $$
  UPDATE kb_chunk SET embed_attempts = greatest(embed_attempts - 1, 0), embed_retry_at = now() + interval '1 minute'
  WHERE id = ANY(ids) AND embedded_at IS NULL
$$;

REVOKE ALL ON FUNCTION kb_embedding_release(varchar[]) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION kb_embedding_release(varchar[]) TO ${app_role};
