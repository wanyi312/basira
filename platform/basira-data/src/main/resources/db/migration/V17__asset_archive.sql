-- 素材归档（工作台“归档”“恢复”）：归档的素材不出现在列表、检索中，不能重新处理；处理结果、图谱证据保留，可以恢复。
ALTER TABLE da_asset
  ADD COLUMN archived_from  VARCHAR(16),   -- 归档前的状态，恢复时回到该状态
  ADD COLUMN archived_at    TIMESTAMPTZ,
  ADD COLUMN archived_by    VARCHAR(40),
  ADD COLUMN archive_reason TEXT;

-- 归档后允许重新上传同一文件（去重和唯一约束都不再算已归档的素材）
DROP INDEX ux_asset_hash;
CREATE UNIQUE INDEX ux_asset_hash ON da_asset (org_id, content_hash)
  WHERE content_hash IS NOT NULL AND status NOT IN ('REJECTED', 'EXPIRED', 'DUPLICATE', 'ARCHIVED');
