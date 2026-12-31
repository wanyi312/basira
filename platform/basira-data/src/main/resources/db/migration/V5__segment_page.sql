-- 文档（PDF）转写段所在的页码（从 1 开始），供问答和报告引用定位。音频、纯文本为空。
ALTER TABLE da_segment ADD COLUMN page INT CHECK (page IS NULL OR page >= 1);
