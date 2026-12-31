-- 交叉印证引用的航迹段（doc/航迹参与交叉印证设计.md 4.4）：印证记录用到的航迹段要保留，原始点到期删除后仍可复查。
ALTER TABLE da_track_segment DROP CONSTRAINT da_track_segment_ref_type_check;
ALTER TABLE da_track_segment ADD CONSTRAINT da_track_segment_ref_type_check
  CHECK (ref_type IN ('alert', 'evidence', 'report', 'assessment', 'corroboration'));
