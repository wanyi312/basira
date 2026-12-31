-- 手法标签（doc/航迹参与交叉印证设计.md 3.2）：断言和证据说明"用什么方式"，编码取自本体 method_tags。
ALTER TABLE da_assertion ADD COLUMN method_tags TEXT[] NOT NULL DEFAULT '{}';
ALTER TABLE gr_evidence ADD COLUMN method_tags TEXT[] NOT NULL DEFAULT '{}';
