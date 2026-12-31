import { MinusCircleOutlined, PlusOutlined } from '@ant-design/icons';
import { type Row } from '@basira/api';
import { DateTime, PageHeader, StatusTag, useErrorMessage } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Button, Card, DatePicker, Form, Input, InputNumber, Select, Space, Table } from 'antd';
import { useState } from 'react';
import { AssessmentSelect, EntitySelect, RelationSelect } from '../components/pickers';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useSearchParams } from 'react-router';
import { biz } from '../biz';
import { AssessmentStructureFields, ConfidenceTag, LikelihoodTag, structurePayload, type AssessmentStructureValues } from '../components/AssessmentStructure';
import { CONFIDENCE_CODES, LIKELIHOOD_CODES } from '../fusion';

interface BasisRef {
  type: 'entity' | 'relation';
  id: string;
}

/** 从 ?basis=type:id[:version] 解析依据对象。 */
export function parseBasis(v: string | null): BasisRef[] {
  if (!v) return [];
  return v
    .split(',')
    .map((x) => x.split(':'))
    .filter((p) => (p[0] === 'entity' || p[0] === 'relation') && p[1])
    .map((p) => ({ type: p[0] as BasisRef['type'], id: p[1] }));
}

/**
 * 研判结论（6.1）：选择图谱对象写结论，引用依据，保存后进入详情页确认、提交审批。
 * 数据/知识服务没有结论列表接口，已有结论从图谱对象、审批或链接进入。
 */
export default function Assessments() {
  const { t } = useTranslation('wb');
  const nav = useNavigate();
  const err = useErrorMessage();
  const [params] = useSearchParams();
  const [busy, setBusy] = useState(false);
  const [openId, setOpenId] = useState('');

  // 列表：按标题查找，按可能性、置信度过滤（11.2）
  const [q, setQ] = useState('');
  const [likelihood, setLikelihood] = useState<string | undefined>();
  const [confidence, setConfidence] = useState<string | undefined>();
  const list = useQuery({
    queryKey: ['assessments', q, likelihood, confidence],
    queryFn: () =>
      biz.get<Row[]>('/assessments', {
        ...(q.trim() ? { q: q.trim() } : {}),
        ...(likelihood ? { likelihood } : {}),
        ...(confidence ? { confidence } : {}),
      }),
  });

  const create = async (v: { title: string; statement: string; basis: BasisRef[]; analyst_rating?: number; valid_until?: { toISOString(): string } } & AssessmentStructureValues) => {
    setBusy(true);
    try {
      const r = await biz.post<Row>('/assessments', {
        ...structurePayload(v),
        title: v.title,
        statement: v.statement,
        basis: v.basis,
        analyst_rating: v.analyst_rating,
        valid_until: v.valid_until?.toISOString(),
      });
      nav(`/assessments/${String(r.id)}`);
    } catch (e) {
      err(e);
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <PageHeader
        title={t('assess.title')}
        extra={
          <Space.Compact>
            <AssessmentSelect value={openId || undefined} onChange={(v) => setOpenId(v ?? '')} aria-label={t('assess.open')} style={{ minWidth: 320 }} />
            <Button disabled={!openId} onClick={() => nav(`/assessments/${openId}`)}>
              {t('assess.open')}
            </Button>
          </Space.Compact>
        }
      />
      <Card
        size="small"
        title={t('assess.list')}
        style={{ marginBlockEnd: 12 }}
        extra={
          <Space wrap>
            <Input.Search allowClear placeholder={t('assess.searchTitle')} onSearch={setQ} style={{ width: 200 }} />
            <Select
              allowClear
              placeholder={t('assess.likelihood')}
              value={likelihood}
              onChange={setLikelihood}
              style={{ width: 160 }}
              options={LIKELIHOOD_CODES.map((c) => ({ value: c, label: t(`assess.likelihoodTerm.${c}`) }))}
            />
            <Select
              allowClear
              placeholder={t('assess.confidence')}
              value={confidence}
              onChange={setConfidence}
              style={{ width: 140 }}
              options={[...CONFIDENCE_CODES.map((c) => ({ value: c, label: t(`assess.confidenceLevel.${c}`) })), { value: 'unknown', label: t('assess.confidenceUnknown') }]}
            />
          </Space>
        }
      >
        <Table
          size="small"
          rowKey={(r) => String(r.id)}
          loading={list.isLoading}
          dataSource={list.data ?? []}
          pagination={{ pageSize: 10, hideOnSinglePage: true }}
          columns={[
            { title: t('common:field.title'), render: (_, r) => <Link to={`/assessments/${String(r.id)}`}><bdi>{String(r.title)}</bdi></Link> },
            { title: t('common:field.status'), width: 120, render: (_, r) => <StatusTag value={String(r.state)} /> },
            { title: t('assess.likelihood'), width: 140, render: (_, r) => <LikelihoodTag code={r.likelihood as string | null} /> },
            { title: t('assess.confidence'), width: 110, render: (_, r) => <ConfidenceTag code={r.confidence as string | null} /> },
            { title: t('common:field.updatedAt'), width: 170, render: (_, r) => <DateTime value={r.updated_at as string} /> },
          ]}
        />
      </Card>
      <Card size="small" title={t('assess.new')}>
        <Form layout="vertical" onFinish={create} initialValues={{ basis: parseBasis(params.get('basis')) }} style={{ maxWidth: 760 }}>
          <Form.Item name="title" label={t('common:field.title')} rules={[{ required: true, whitespace: true }]}>
            <Input maxLength={500} dir="auto" />
          </Form.Item>
          <Form.Item name="statement" label={t('assess.statement')} rules={[{ required: true, whitespace: true }]}>
            <Input.TextArea rows={6} maxLength={20000} dir="auto" />
          </Form.Item>
          <Form.List
            name="basis"
            rules={[{ validator: async (_, v: BasisRef[]) => { if (!v || v.length === 0) throw new Error(t('assess.needBasis')); } }]}
          >
            {(items, { add, remove }, { errors }) => (
              <Form.Item label={t('assess.basis')}>
                {items.map((it) => (
                  <Space key={it.key} align="baseline">
                    <Form.Item name={[it.name, 'type']} rules={[{ required: true }]}>
                      <Select style={{ width: 120 }} options={['entity', 'relation'].map((x) => ({ value: x, label: t(`common:object.${x}`) }))} />
                    </Form.Item>
                    <Form.Item noStyle shouldUpdate>
                      {({ getFieldValue }) => (
                        <Form.Item name={[it.name, 'id']} rules={[{ required: true, message: t('picker.required') }]}>
                          {getFieldValue(['basis', it.name, 'type']) === 'relation' ? (
                            <RelationSelect aria-label={t('common:object.relation')} />
                          ) : (
                            <EntitySelect aria-label={t('common:object.entity')} />
                          )}
                        </Form.Item>
                      )}
                    </Form.Item>
                    <Button type="text" icon={<MinusCircleOutlined />} aria-label={t('common:action.delete')} onClick={() => remove(it.name)} />
                  </Space>
                ))}
                <Button type="dashed" icon={<PlusOutlined />} onClick={() => add({ type: 'relation' })}>
                  {t('assess.addBasis')}
                </Button>
                <Form.ErrorList errors={errors} />
              </Form.Item>
            )}
          </Form.List>
          <AssessmentStructureFields />
          <Space>
            <Form.Item name="analyst_rating" label={t('assess.rating')} tooltip={t('assess.ratingHint')}>
              <InputNumber min={1} max={6} />
            </Form.Item>
            <Form.Item name="valid_until" label={t('assess.validUntil')} tooltip={t('assess.validHint')}>
              <DatePicker showTime />
            </Form.Item>
          </Space>
          <Button type="primary" htmlType="submit" loading={busy}>
            {t('common:action.save')}
          </Button>
        </Form>
      </Card>
    </>
  );
}
