-- 审计记录归档（审计服务详细设计第 7 章，2026-12-17 实现；保留期按默认：在线 12 个月，归档再保留 3 年）。
-- 满保留期的月分区：全量校验 → 导出为压缩文件（连同该月锚点、清单）写入对象锁定的归档桶 → 卸载并删除分区。
-- 已归档记录的（链、序号、哈希）留在 au_archived_seq，在线校验遇到已归档的序号时据此衔接哈希链。

CREATE TABLE au_archive (
  month          DATE         PRIMARY KEY,           -- 该月第一天（UTC）
  partition_name VARCHAR(32)  NOT NULL,
  status         VARCHAR(12)  NOT NULL CHECK (status IN ('EXPORTED', 'ARCHIVED', 'FAILED')),
  rows           BIGINT,
  file_key       TEXT,
  file_sha256    CHAR(64),
  manifest_key   TEXT,
  retain_until   TIMESTAMPTZ,
  error          TEXT,
  created_at     TIMESTAMPTZ  NOT NULL,
  archived_at    TIMESTAMPTZ
);

CREATE TABLE au_archived_seq (
  chain_id  SMALLINT  NOT NULL,
  seq       BIGINT    NOT NULL,
  hash      CHAR(64)  NOT NULL,
  month     DATE      NOT NULL REFERENCES au_archive(month),
  PRIMARY KEY (chain_id, seq)
);

-- 安全审计员申请查看归档时，校验通过的记录恢复到这里（副本，7 天后清除）
CREATE TABLE au_archive_restore (LIKE au_record INCLUDING DEFAULTS);
ALTER TABLE au_archive_restore ADD COLUMN archive_month DATE NOT NULL, ADD COLUMN restored_at TIMESTAMPTZ NOT NULL;
CREATE INDEX ix_au_restore ON au_archive_restore (archive_month, occurred_at);

-- 卸载并删除已归档的分区（表所有者执行）。只能删除：已归档、早于在线保留期（至少 12 个月）的整月分区。
CREATE FUNCTION au_drop_archived_partition(p_month date, p_online_months int) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
  name text := 'au_record_' || to_char(p_month, 'YYYYMM');
BEGIN
  IF p_online_months < 12 THEN
    RAISE EXCEPTION 'online retention must be at least 12 months';
  END IF;
  IF p_month <> date_trunc('month', p_month)::date
     OR p_month >= (date_trunc('month', now()) - make_interval(months => p_online_months))::date THEN
    RAISE EXCEPTION 'partition % is still within the online retention period', name;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM au_archive WHERE month = p_month AND status = 'ARCHIVED') THEN
    RAISE EXCEPTION 'partition % has not been archived', name;
  END IF;
  IF (SELECT count(*) FROM au_archived_seq WHERE month = p_month)
     <> (SELECT rows FROM au_archive WHERE month = p_month) THEN
    RAISE EXCEPTION 'archive index of % is incomplete', name;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM pg_class WHERE relname = name) THEN
    RETURN false;
  END IF;
  EXECUTE format('ALTER TABLE au_record DETACH PARTITION %I', name);
  EXECUTE format('DROP TABLE %I', name);
  RETURN true;
END $$;
REVOKE ALL ON FUNCTION au_drop_archived_partition(date, int) FROM PUBLIC;

GRANT SELECT, INSERT, UPDATE ON au_archive TO ${app_role};
GRANT SELECT, INSERT ON au_archived_seq TO ${app_role};
GRANT SELECT, INSERT, DELETE ON au_archive_restore TO ${app_role};
GRANT EXECUTE ON FUNCTION au_drop_archived_partition(date, int) TO ${app_role};
