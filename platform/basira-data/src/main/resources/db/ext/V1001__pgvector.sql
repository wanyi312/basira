-- pgvector（待确认问题第 40 项）。部署时启用：DATA_EXT_PGVECTOR=true（迁移位置同 V1000）。
-- 向量维度与向量模型一致（第 19 项：1024）。其他维度的向量不进入 vec 列，语义检索不会命中它们。
CREATE EXTENSION IF NOT EXISTS vector;

ALTER TABLE da_embedding ADD COLUMN vec vector(1024)
  GENERATED ALWAYS AS (CASE WHEN dims = 1024 THEN embedding::vector(1024) END) STORED;
CREATE INDEX ix_da_embedding_vec ON da_embedding USING hnsw (vec vector_cosine_ops);
