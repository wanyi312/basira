import { MinusCircleOutlined, PlusOutlined } from '@ant-design/icons';
import { Button, Descriptions, Form, Input, Select, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { CONFIDENCE_CODES, LIKELIHOOD_CODES } from '../fusion';

/** 结论的结构化字段（设计 11.2，决策 4 方案 A 的默认值）：可能性、置信度和理由、备选假设、情报缺口。 */
export interface AssessmentStructureValues {
  likelihood?: string | null;
  confidence?: string | null;
  confidence_rationale?: string | null;
  alternatives?: string[];
  gaps?: { gap: string; suggestion?: string | null }[];
}

/** 提交前整理：去掉空行；没有置信度时不带理由。 */
export function structurePayload(v: AssessmentStructureValues): Record<string, unknown> {
  const confidence = v.confidence || null;
  return {
    likelihood: v.likelihood || null,
    confidence,
    confidence_rationale: confidence ? (v.confidence_rationale?.trim() ?? null) : null,
    alternatives: (v.alternatives ?? []).map((x) => (x ?? '').trim()).filter(Boolean),
    gaps: (v.gaps ?? [])
      .map((g) => ({ gap: (g?.gap ?? '').trim(), suggestion: (g?.suggestion ?? '').trim() }))
      .filter((g) => g.gap),
  };
}

/** 表单字段（放在已有的 Form 中）。 */
export function AssessmentStructureFields() {
  const { t } = useTranslation('wb');
  return (
    <>
      <Space wrap align="start">
        <Form.Item name="likelihood" label={t('assess.likelihood')} tooltip={t('assess.likelihoodHint')}>
          <Select
            allowClear
            style={{ width: 200 }}
            placeholder={t('assess.notSet')}
            options={LIKELIHOOD_CODES.map((c) => ({ value: c, label: t(`assess.likelihoodTerm.${c}`) }))}
          />
        </Form.Item>
        <Form.Item name="confidence" label={t('assess.confidence')} tooltip={t('assess.confidenceHint')}>
          <Select
            allowClear
            style={{ width: 160 }}
            placeholder={t('assess.confidenceUnknown')}
            options={CONFIDENCE_CODES.map((c) => ({ value: c, label: t(`assess.confidenceLevel.${c}`) }))}
          />
        </Form.Item>
      </Space>
      <Form.Item noStyle shouldUpdate={(a, b) => a.confidence !== b.confidence}>
        {({ getFieldValue }) =>
          getFieldValue('confidence') ? (
            <Form.Item
              name="confidence_rationale"
              label={t('assess.confidenceRationale')}
              rules={[{ required: true, whitespace: true, message: t('assess.rationaleRequired') }]}
            >
              <Input.TextArea rows={2} maxLength={2000} dir="auto" />
            </Form.Item>
          ) : null
        }
      </Form.Item>
      <Form.Item label={t('assess.alternatives')}>
        <Form.List name="alternatives">
          {(fields, { add, remove }) => (
            <Space direction="vertical" style={{ width: '100%' }}>
              {fields.map((fld) => (
                <Space.Compact key={fld.key} style={{ width: '100%' }}>
                  <Form.Item name={fld.name} noStyle>
                    <Input maxLength={1000} dir="auto" />
                  </Form.Item>
                  <Button icon={<MinusCircleOutlined />} onClick={() => remove(fld.name)} aria-label={t('common:action.delete')} />
                </Space.Compact>
              ))}
              {fields.length < 10 && (
                <Button type="dashed" size="small" icon={<PlusOutlined />} onClick={() => add('')}>
                  {t('assess.addAlternative')}
                </Button>
              )}
            </Space>
          )}
        </Form.List>
      </Form.Item>
      <Form.Item label={t('assess.gaps')}>
        <Form.List name="gaps">
          {(fields, { add, remove }) => (
            <Space direction="vertical" style={{ width: '100%' }}>
              {fields.map((fld) => (
                <Space.Compact key={fld.key} style={{ width: '100%' }}>
                  <Form.Item name={[fld.name, 'gap']} noStyle>
                    <Input maxLength={1000} dir="auto" placeholder={t('assess.gap')} />
                  </Form.Item>
                  <Form.Item name={[fld.name, 'suggestion']} noStyle>
                    <Input maxLength={1000} dir="auto" placeholder={t('assess.gapSuggestion')} />
                  </Form.Item>
                  <Button icon={<MinusCircleOutlined />} onClick={() => remove(fld.name)} aria-label={t('common:action.delete')} />
                </Space.Compact>
              ))}
              {fields.length < 20 && (
                <Button type="dashed" size="small" icon={<PlusOutlined />} onClick={() => add({ gap: '', suggestion: '' })}>
                  {t('assess.addGap')}
                </Button>
              )}
            </Space>
          )}
        </Form.List>
      </Form.Item>
    </>
  );
}

export function LikelihoodTag({ code }: { code?: string | null }) {
  const { t } = useTranslation('wb');
  return code ? <Tag color="purple">{t(`assess.likelihoodTerm.${code}`, { defaultValue: code })}</Tag> : null;
}

export function ConfidenceTag({ code }: { code?: string | null }) {
  const { t } = useTranslation('wb');
  if (!code) return <Tag>{t('assess.confidenceUnknown')}</Tag>;
  return <Tag color={code === 'high' ? 'green' : code === 'medium' ? 'gold' : 'default'}>{t(`assess.confidenceLevel.${code}`, { defaultValue: code })}</Tag>;
}

/** 详情页的显示。 */
export function AssessmentStructureView({ a }: { a: AssessmentStructureValues }) {
  const { t } = useTranslation('wb');
  const alternatives = a.alternatives ?? [];
  const gaps = a.gaps ?? [];
  return (
    <Descriptions size="small" column={1} bordered>
      <Descriptions.Item label={t('assess.likelihood')}>
        {a.likelihood ? <LikelihoodTag code={a.likelihood} /> : <Typography.Text type="secondary">{t('assess.notSet')}</Typography.Text>}
      </Descriptions.Item>
      <Descriptions.Item label={t('assess.confidence')}>
        <ConfidenceTag code={a.confidence} />
        {a.confidence_rationale && (
          <div style={{ whiteSpace: 'pre-wrap', marginBlockStart: 4 }}>
            <bdi>{a.confidence_rationale}</bdi>
          </div>
        )}
      </Descriptions.Item>
      <Descriptions.Item label={t('assess.alternatives')}>
        {alternatives.length ? (
          <ul style={{ margin: 0, paddingInlineStart: 18 }}>
            {alternatives.map((x, i) => (
              <li key={i}>
                <bdi>{x}</bdi>
              </li>
            ))}
          </ul>
        ) : (
          <Typography.Text type="secondary">{t('assess.none')}</Typography.Text>
        )}
      </Descriptions.Item>
      <Descriptions.Item label={t('assess.gaps')}>
        {gaps.length ? (
          <ul style={{ margin: 0, paddingInlineStart: 18 }}>
            {gaps.map((g, i) => (
              <li key={i}>
                <bdi>{g.gap}</bdi>
                {g.suggestion && (
                  <Typography.Text type="secondary">
                    {' '}
                    — <bdi>{g.suggestion}</bdi>
                  </Typography.Text>
                )}
              </li>
            ))}
          </ul>
        ) : (
          <Typography.Text type="secondary">{t('assess.none')}</Typography.Text>
        )}
      </Descriptions.Item>
    </Descriptions>
  );
}
