-- 身份不符航迹规则（doc/身份不符航迹规则设计.md）：每条航迹上一个有效呼号及其最后出现时间，用于判断呼号变化
ALTER TABLE biz_track_last ADD COLUMN callsign VARCHAR(16), ADD COLUMN callsign_at TIMESTAMPTZ;
