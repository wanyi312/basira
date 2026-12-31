-- 证据作废（2026-12-23）：证据不删除，只标记作废；作废的证据不再计入证据数、时间线、素材图谱和证据列表。
-- 第一个用途：撤销说话人身份确认时，把确认时写入图谱的证据作废。
ALTER TABLE gr_evidence ADD COLUMN voided_at TIMESTAMPTZ;
ALTER TABLE gr_evidence ADD COLUMN voided_by VARCHAR(40);
ALTER TABLE gr_evidence ADD COLUMN void_reason VARCHAR(500);
ALTER TABLE gr_evidence ADD CONSTRAINT ck_evidence_void CHECK ((voided_at IS NULL) = (void_reason IS NULL));

-- 说话人身份确认写入图谱的证据（实体证据，以及与同一录音中其他已确认说话人的通联关系证据），撤销时据此作废
ALTER TABLE da_speaker_identity ADD COLUMN evidence_ids TEXT[] NOT NULL DEFAULT '{}';
