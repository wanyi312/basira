-- 阶段 1 第 1-3 项（评审 Z04、Z17 密级变更部分）

-- 获取记录：一份内容可以有多次获取（谁、何时、什么密级、什么说明）。重复上传不再丢掉上传人的密级和说明。
CREATE TABLE da_asset_acquisition (
  id               VARCHAR(40)  PRIMARY KEY,
  org_id           VARCHAR(32)  NOT NULL,
  asset_id         VARCHAR(40)  NOT NULL,       -- 内容所在的素材
  upload_asset_id  VARCHAR(40)  NOT NULL,       -- 这次获取登记的素材（重复上传时是被判为重复的那条）
  kind             VARCHAR(12)  NOT NULL CHECK (kind IN ('ORIGINAL', 'DUPLICATE')),
  uploader_id      VARCHAR(48),
  source_id        VARCHAR(40),
  classification   VARCHAR(16)  NOT NULL,
  file_name        TEXT,
  description      TEXT,
  created_at       TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_acquisition_asset ON da_asset_acquisition (asset_id, created_at);

-- 元数据纠正记录（密级、语种）：谁、何时、从什么改成什么、依据、审批单
CREATE TABLE da_asset_correction (
  id           VARCHAR(40)  PRIMARY KEY,
  org_id       VARCHAR(32)  NOT NULL,
  asset_id     VARCHAR(40)  NOT NULL,
  field        VARCHAR(16)  NOT NULL CHECK (field IN ('classification', 'language')),
  old_value    VARCHAR(16),
  new_value    VARCHAR(16)  NOT NULL,
  reason       TEXT         NOT NULL,
  actor_id     VARCHAR(48)  NOT NULL,
  approval_id  VARCHAR(40),
  created_at   TIMESTAMPTZ  NOT NULL
);
CREATE INDEX ix_correction_asset ON da_asset_correction (asset_id, created_at);

ALTER TABLE da_asset_acquisition ENABLE ROW LEVEL SECURITY;
CREATE POLICY da_asset_acquisition_org_select ON da_asset_acquisition FOR SELECT USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
CREATE POLICY da_asset_acquisition_org_insert ON da_asset_acquisition FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT ON da_asset_acquisition TO ${app_role};

ALTER TABLE da_asset_correction ENABLE ROW LEVEL SECURITY;
CREATE POLICY da_asset_correction_org_select ON da_asset_correction FOR SELECT USING (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
CREATE POLICY da_asset_correction_org_insert ON da_asset_correction FOR INSERT WITH CHECK (current_setting('app.cross_org', true) = 'on'
  OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT ON da_asset_correction TO ${app_role};

-- 补录已有素材的获取记录：用户上传按登记时的元数据；判为重复的上传记到原素材名下（重复上传时的密级仍是那次声明的）
INSERT INTO da_asset_acquisition (id, org_id, asset_id, upload_asset_id, kind, uploader_id, source_id, classification, file_name,
                                  description, created_at)
SELECT 'ACQ-' || a.id, a.org_id, coalesce(a.duplicate_of, a.id), a.id,
       CASE WHEN a.status = 'DUPLICATE' THEN 'DUPLICATE' ELSE 'ORIGINAL' END,
       a.metadata->>'uploader_id', a.source_id, a.classification, a.metadata->>'file_name', a.metadata->>'description',
       coalesce(a.stored_at, a.ingested_at)
  FROM da_asset a
 WHERE a.status NOT IN ('UPLOADING', 'REJECTED', 'EXPIRED')
   AND (a.status <> 'DUPLICATE' OR a.duplicate_of IS NOT NULL);
