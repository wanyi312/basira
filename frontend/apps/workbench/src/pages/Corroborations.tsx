import { type Row } from '@basira/api';
import { Can } from '@basira/auth';
import { ActionButton, DateTime, JsonView, PageHeader, StatusTag, errorText, parseJson, useErrorMessage, useFormat } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, App, Button, Card, Col, Descriptions, Form, Input, Progress, Row as AntRow, Select, Space, Table, Tabs, Tag } from 'antd';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router';
import { AssessmentSelect, EntitySelect, RelationSelect } from '../components/pickers';
import { biz } from '../biz';
import { ObjectLink } from '../components/links';

interface Dim {
  score: number;
  note?: string;
}

const STRENGTH_COLOR: Record<string, string> = { strong: 'green', mid: 'blue', weak: 'default' };

function RecordView({ type, id }: { type: string; id: string }) {
  const { t } = useTranslation('wb');
  const f = useFormat();
  const q = useQuery({ queryKey: ['corroboration', type, id], queryFn: () => biz.get<Row>(`/corroborations/${type}/${id}`), retry: false });
  if (q.isError) return <Alert type="info" showIcon message={errorText(q.error)} />;
  const r = q.data;
  if (!r) return null;
  const dims = (r.dimensions ?? {}) as Record<string, Dim>;
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Descriptions size="small" bordered column={{ xs: 1, md: 2 }}>
        <Descriptions.Item label={t('corr.object')}>
          <ObjectLink type={type} id={id} />
        </Descriptions.Item>
        <Descriptions.Item label={t('corr.strength')}>
          <Tag color={STRENGTH_COLOR[String(r.strength)]}>{t(`common:strength.${String(r.strength)}`)}</Tag>
          <span>{t('corr.suggestedCredibility', { value: String(r.suggested_credibility ?? '') })}</span>
        </Descriptions.Item>
        <Descriptions.Item label={t('corr.score')}>{f.number(r.weighted_score as number, 2)}</Descriptions.Item>
        <Descriptions.Item label={t('corr.ruleset')}>v{String(r.ruleset_version)}</Descriptions.Item>
        <Descriptions.Item label={t('corr.narrative')} span={2}>
          <span dir="auto">{String(r.narrative ?? '')}</span>
        </Descriptions.Item>
      </Descriptions>
      <Card size="small" title={t('corr.dimensions')}>
        {Object.entries(dims).map(([k, d]) => (
          <div key={k} style={{ marginBlockEnd: 8 }}>
            <Space>
              <b>{t(`corr.dim.${k}`, { defaultValue: k })}</b>
              <span dir="auto" style={{ color: 'var(--basira-text-muted)' }}>{d.note}</span>
            </Space>
            <div dir="ltr">
              <Progress percent={Math.round(d.score * 100)} size="small" />
            </div>
          </div>
        ))}
        {((r.missing_dimensions as string[]) ?? []).map((k) => (
          <Tag key={k}>{t('corr.missing', { dim: t(`corr.dim.${k}`, { defaultValue: k }) })}</Tag>
        ))}
      </Card>
      {((r.tracks as Row[]) ?? []).length > 0 && (
        <Card size="small" title={t('corr.tracks')}>
          <Table<Row>
            size="small"
            rowKey={(x) => String(x.track_key)}
            pagination={false}
            dataSource={(r.tracks as Row[]) ?? []}
            columns={[
              {
                title: t('corr.tracks'),
                width: 180,
                render: (_, x) => (
                  <Space direction="vertical" size={0}>
                    <bdi>{String(x.callsign || x.track_key)}</bdi>
                    <Tag color={x.counted ? 'blue' : 'default'}>{t(x.counted ? 'corr.trackCounted' : 'corr.trackCandidate')}</Tag>
                  </Space>
                ),
              },
              { title: t('corr.narrative'), render: (_, x) => <span dir="auto">{String(x.note ?? '')}</span> },
            ]}
          />
        </Card>
      )}
      <Card size="small" title={t('corr.history')}>
        <Table<Row>
          size="small"
          rowKey={(h) => `${String(h.version)}`}
          dataSource={(r.history as Row[]) ?? []}
          columns={[
            { title: t('common:field.version'), dataIndex: 'version', width: 70 },
            { title: t('corr.strength'), render: (_, h) => t(`common:strength.${String(h.strength)}`, { defaultValue: String(h.strength) }) },
            { title: t('corr.score'), render: (_, h) => f.number(h.weighted_score as number, 2) },
            { title: t('common:field.updatedAt'), render: (_, h) => <DateTime value={(h.updated_at ?? h.archived_at) as string} /> },
          ]}
        />
      </Card>
    </Space>
  );
}

function Rulesets() {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const err = useErrorMessage();
  const q = useQuery({ queryKey: ['corr-rulesets'], queryFn: () => biz.get<Row>('/corroboration-rulesets') });
  const versions = (q.data?.versions as Row[]) ?? [];
  const draft = versions.find((v) => v.status === 'DRAFT');
  const [text, setText] = useState('');
  useEffect(() => {
    const base = draft?.config ?? versions.find((v) => v.status === 'PUBLISHED')?.config ?? q.data?.default;
    if (base) setText(JSON.stringify(base, null, 2));
  }, [q.data]); // eslint-disable-line react-hooks/exhaustive-deps

  const save = async () => {
    try {
      await biz.put('/corroboration-rulesets/draft', { config: parseJson(text), ...(draft ? { row_version: draft.row_version } : {}) });
      void message.success(t('common:saved'));
      void q.refetch();
    } catch (e) {
      err(e);
    }
  };

  return (
    <AntRow gutter={16}>
      <Col xs={24} lg={10}>
        <Table<Row>
          size="small"
          rowKey={(v) => String(v.version)}
          dataSource={versions}
          expandable={{ expandedRowRender: (v) => <JsonView value={v.config} /> }}
          columns={[
            { title: t('common:field.version'), dataIndex: 'version', width: 70 },
            { title: t('common:field.status'), render: (_, v) => <StatusTag value={String(v.status)} /> },
            { title: t('common:field.updatedAt'), render: (_, v) => <DateTime value={v.updated_at as string} /> },
          ]}
        />
        <div style={{ color: 'var(--basira-text-muted)' }}>{t('corr.current', { version: String(q.data?.current_version ?? 0) })}</div>
      </Col>
      <Col xs={24} lg={14}>
        <Can perm="biz.corroboration-ruleset:edit" write fallback={<JsonView value={draft?.config ?? q.data?.default} />}>
          <Input.TextArea rows={18} dir="ltr" style={{ fontFamily: 'monospace', fontSize: 12 }} value={text} onChange={(e) => setText(e.target.value)} />
          <Space style={{ marginBlockStart: 8 }}>
            <Button onClick={() => void save()}>{t('corr.saveDraft')}</Button>
            {draft && (
              <ActionButton
                label={t('corr.submit')}
                description={t('corr.submitDesc')}
                button={{ type: 'primary' }}
                onSubmit={(_, key) => biz.post('/corroboration-rulesets/draft:submit', {}, key)}
                onDone={() => {
                  void message.success(t('common:submittedForApproval'));
                  void q.refetch();
                }}
              />
            )}
          </Space>
        </Can>
      </Col>
    </AntRow>
  );
}

/** 交叉印证（6.1）：印证记录（强度、各维度得分、理由、缺失项）与规则集维护。 */
export default function Corroborations() {
  const { t } = useTranslation('wb');
  const [params, setParams] = useSearchParams();
  const type = params.get('type') ?? 'relation';
  const id = params.get('id') ?? '';
  return (
    <>
      <PageHeader title={t('corr.title')} sub={t('corr.hint')} />
      <Tabs
        items={[
          {
            key: 'record',
            label: t('corr.records'),
            children: (
              <>
                <Form layout="inline" initialValues={{ type, id: id || undefined }} onFinish={(v: { type: string; id: string }) => setParams({ type: v.type, id: v.id })}>
                  <Form.Item name="type">
                    <Select aria-label={t('picker.objectType')} style={{ width: 140 }} options={['relation', 'entity', 'assessment'].map((x) => ({ value: x, label: t(`common:object.${x}`) }))} />
                  </Form.Item>
                  <Form.Item noStyle shouldUpdate={(a, b) => a.type !== b.type}>
                    {({ getFieldValue }) => {
                      const kind = getFieldValue('type') as string;
                      return (
                        <Form.Item name="id" rules={[{ required: true, message: t('picker.required') }]}>
                          {kind === 'entity' ? (
                            <EntitySelect aria-label={t('common:object.entity')} />
                          ) : kind === 'assessment' ? (
                            <AssessmentSelect aria-label={t('common:object.assessment')} />
                          ) : (
                            <RelationSelect aria-label={t('common:object.relation')} />
                          )}
                        </Form.Item>
                      );
                    }}
                  </Form.Item>
                  <Button htmlType="submit" type="primary">
                    {t('corr.lookup')}
                  </Button>
                </Form>
                <div style={{ marginBlockStart: 16 }}>{id && <RecordView type={type} id={id} />}</div>
              </>
            ),
          },
          { key: 'rulesets', label: t('corr.rulesets'), children: <Rulesets /> },
        ]}
      />
    </>
  );
}
