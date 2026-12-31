-- 机器处理任务的处理记录（2026-12-22）：每个步骤用的提供方、模型、网络（内网 / 外部），以及是否经外部模型处理。
-- 由模型引擎随机器结果写入；旧任务为空。素材详情的“处理记录”据此显示。
ALTER TABLE da_machine_task ADD COLUMN processing JSONB;
ALTER TABLE da_machine_task ADD CONSTRAINT ck_task_processing
  CHECK (processing IS NULL OR jsonb_typeof(processing) = 'object');
