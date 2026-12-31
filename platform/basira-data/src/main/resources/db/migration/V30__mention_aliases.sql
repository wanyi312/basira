-- 提及的别名（doc/实体手工合并设计.md 第 9 节）：原文明说的"又名、化名"，融合时归到同一实体
ALTER TABLE da_mention ADD COLUMN aliases TEXT[] NOT NULL DEFAULT '{}';
