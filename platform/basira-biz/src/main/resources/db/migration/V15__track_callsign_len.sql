-- 船名最长 20 个字符（AIS），V14 的 16 不够：放宽到 32
ALTER TABLE biz_track_last ALTER COLUMN callsign TYPE VARCHAR(32);
