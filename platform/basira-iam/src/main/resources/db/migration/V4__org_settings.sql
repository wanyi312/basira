-- 组织设置（由组织管理员维护）。目前只有 workbench_watermark：工作台页面是否加“姓名 · 工号 · 时间”水印（待确认问题第 31 项）
ALTER TABLE iam_org ADD COLUMN settings JSONB NOT NULL DEFAULT '{}'::jsonb;
