-- 融合研判第二期 11.2（总报告 2-2 的一部分，决策 4 方案 A 的默认值）：结论的结构化字段。
-- 可能性、置信度存编码，不存文字；界面按语言显示。置信度为空表示“未知”，不默认填值（Z43）。
ALTER TABLE gr_assessment
  ADD COLUMN likelihood VARCHAR(20) CHECK (likelihood IN ('almost_certain', 'very_likely', 'likely', 'roughly_even',
    'unlikely', 'very_unlikely', 'almost_no_chance')),
  ADD COLUMN confidence VARCHAR(8) CHECK (confidence IN ('high', 'medium', 'low')),
  ADD COLUMN confidence_rationale TEXT,
  ADD COLUMN alternatives JSONB NOT NULL DEFAULT '[]'::jsonb,
  ADD COLUMN gaps JSONB NOT NULL DEFAULT '[]'::jsonb,
  ADD CONSTRAINT ck_assessment_confidence_rationale CHECK (confidence IS NULL OR confidence_rationale IS NOT NULL);
