-- 阶段 2 第 2-8e 项（评审 R5-P04）：属性按来源保存。
-- 每个属性值是一条“断言”：谁（哪个来源、哪份素材、哪条提及）说这个实体的这个属性是这个值、可靠度如何。
-- 同一属性可以有多个来源的不同取值，冲突可见；实体上的 properties 只是显示值的投影（人工录入优先，其次来源可靠度，再次时间新近）。
-- 不能整体覆盖：只能新增一个来源的值，或撤回某个值。合并时复制被合并实体的值（记合并记录），拆分时按合并记录删回。

CREATE TABLE gr_property_value (
  id              VARCHAR(40)  PRIMARY KEY,
  org_id          VARCHAR(32)  NOT NULL,
  entity_id       VARCHAR(40)  NOT NULL REFERENCES gr_entity(id),
  property        VARCHAR(64)  NOT NULL,
  value           JSONB        NOT NULL,
  -- manual：分析员录入；extracted：模型从素材抽取；legacy：本表启用前实体上已有的值
  source_kind     VARCHAR(16)  NOT NULL CHECK (source_kind IN ('manual', 'extracted', 'legacy')),
  asset_id        VARCHAR(40),
  asset_org_id    VARCHAR(32),
  segment_id      VARCHAR(40),
  mention_id      VARCHAR(40),
  reliability     CHAR(1)      CHECK (reliability IN ('A', 'B', 'C', 'D', 'E', 'F')),
  credibility     SMALLINT     CHECK (credibility BETWEEN 1 AND 6),
  note            VARCHAR(500),
  asserted_by     VARCHAR(64),
  asserted_at     TIMESTAMPTZ  NOT NULL,
  -- 合并时从被合并实体复制来的值：原实体、原值、合并记录（拆分时按合并记录删除）
  merged_from     VARCHAR(40),
  copied_from     VARCHAR(40),
  merge_log_id    VARCHAR(40),
  retracted_at    TIMESTAMPTZ,
  retracted_by    VARCHAR(64),
  retract_reason  VARCHAR(500),
  created_at      TIMESTAMPTZ  NOT NULL,
  FOREIGN KEY (asset_id, asset_org_id) REFERENCES da_asset (id, org_id),
  CHECK (asset_org_id IS NULL OR asset_org_id IN (org_id, 'PUBLIC')),
  CHECK ((asset_id IS NULL) = (asset_org_id IS NULL))
);
CREATE INDEX ix_property_value_entity ON gr_property_value (entity_id) WHERE retracted_at IS NULL;
CREATE INDEX ix_property_value_mention ON gr_property_value (mention_id) WHERE mention_id IS NOT NULL AND retracted_at IS NULL;
CREATE INDEX ix_property_value_merge ON gr_property_value (merge_log_id) WHERE merge_log_id IS NOT NULL;

ALTER TABLE gr_property_value ENABLE ROW LEVEL SECURITY;
CREATE POLICY gr_property_value_org_select ON gr_property_value FOR SELECT
  USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true)
         OR (org_id = 'PUBLIC' AND coalesce(current_setting('app.org_id', true), '') <> ''));
CREATE POLICY gr_property_value_org_insert ON gr_property_value FOR INSERT
  WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
CREATE POLICY gr_property_value_org_update ON gr_property_value FOR UPDATE
  USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true))
  WITH CHECK (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
CREATE POLICY gr_property_value_org_delete ON gr_property_value FOR DELETE
  USING (current_setting('app.cross_org', true) = 'on' OR org_id = current_setting('app.org_id', true));
GRANT SELECT, INSERT, UPDATE, DELETE ON gr_property_value TO ${app_role};

-- 提及上的属性（模型抽取，如船旗、机型）：融合时作为该素材来源的属性值写入
ALTER TABLE da_mention ADD COLUMN properties JSONB NOT NULL DEFAULT '{}';

-- 现有的属性值记为 legacy 来源（时间取实体的更新时间），投影结果与现在的显示值相同
INSERT INTO gr_property_value (id, org_id, entity_id, property, value, source_kind, asserted_at, created_at)
SELECT 'PVL' || substr(md5(e.id || '|' || p.key), 1, 24), e.org_id, e.id, p.key, p.value, 'legacy', e.updated_at, now()
FROM gr_entity e, jsonb_each(e.properties) p
WHERE e.properties <> '{}'::jsonb AND p.value <> 'null'::jsonb;
