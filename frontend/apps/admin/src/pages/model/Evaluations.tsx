import type { Row } from '@basira/api';
import { PageHeader } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Descriptions, Drawer, Form, Select, Table, Tag, Typography } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { cell, ConfigTable } from '../../components/ConfigTable';

const TEMPLATE = {
  capability: 'translate',
  name: '新闻英译中',
  classification: 'INTERNAL',
  params: { target: 'zh' },
  items: [{ input: { text: 'Ever Given arrived at Tartus.', source_language: 'en' }, reference: { text: '长赐号抵达塔尔图斯。' } }],
};

/**
 * 模型评测（系统管理员，第 12 章）：评测集是输入和参考答案；对某个提供方执行评测，得到 chrF（翻译、摘要）、
 * F1（实体抽取）或 WER（转写），可设为基线，之后的评测显示与基线的差。
 */
export default function Evaluations() {
  const { t } = useTranslation('admin');
  const [setId, setSetId] = useState<string | null>(null);
  const providers = useQuery({ queryKey: ['me-providers'], queryFn: () => call.get<Row[]>('model', '/admin/providers') });
  return (
    <>
      <ConfigTable
        title={t('evaluations.title')}
        sub={t('evaluations.sub')}
        queryKey={['me-eval-sets']}
        load={() => call.get<Row[]>('model', '/admin/evaluations/sets')}
        columns={['name', 'capability', 'classification', 'items', 'baseline_run_id', 'created_at']}
        create={{ label: t('evaluations.createSet'), template: TEMPLATE, run: (v, key) => call.post('model', '/admin/evaluations/sets', v.body, key) }}
        actions={[
          {
            label: t('evaluations.run'),
            reason: 'none',
            fields: (r) => (
              <Form.Item name="provider_id" label={t('field.provider_id')} rules={[{ required: true }]}>
                <Select
                  options={(providers.data ?? [])
                    .filter((p) => p.capability === r.capability && p.kind !== 'WORKER' && p.status !== 'DISABLED')
                    .map((p) => ({ value: String(p.id), label: `${p.name} · ${p.model_name} ${p.model_version} (${p.network})` }))}
                />
              </Form.Item>
            ),
            run: (r, v, key) => call.post('model', `/admin/evaluations/sets/${r.id}/runs`, { provider_id: v.provider_id }, key),
            onDone: () => undefined,
          },
          { label: t('evaluations.runs'), direct: true, write: false, run: async (r) => setSetId(String(r.id)) },
        ]}
      />
      <Drawer open={setId != null} width={1000} title={t('evaluations.runs')} onClose={() => setSetId(null)} destroyOnHidden>
        {setId && <Runs setId={setId} />}
      </Drawer>
    </>
  );
}

function Runs({ setId }: { setId: string }) {
  const { t } = useTranslation('admin');
  const [runId, setRunId] = useState<string | null>(null);
  return (
    <>
      <ConfigTable
        title=""
        queryKey={['me-eval-runs', setId, 'table']}
        load={() => call.get<Row[]>('model', '/admin/evaluations/runs', { set_id: setId })}
        detail={false}
        columns={[
          'model_name',
          'model_version',
          'prompt_version',
          'status',
          { key: 'progress', render: (_v, r) => `${r.done ?? 0}` },
          { key: 'metric', render: (_v, r) => metric(r) },
          { key: 'delta_vs_baseline', render: (v, r) => delta(v, r) },
          { key: 'is_baseline', render: (v) => (v ? <Tag color="blue">{t('evaluations.baseline')}</Tag> : null) },
          'started_at',
        ]}
        actions={[
          { label: t('evaluations.detail'), direct: true, write: false, run: async (r) => setRunId(String(r.id)) },
          {
            label: t('evaluations.setBaseline'),
            reason: 'required',
            show: (r) => r.status === 'SUCCEEDED' && !r.is_baseline,
            run: (r, _v, key) => call.post('model', `/admin/evaluations/runs/${r.id}/baseline`, {}, key),
          },
        ]}
      />
      <Drawer open={runId != null} width={900} onClose={() => setRunId(null)} destroyOnHidden>
        {runId && <RunDetail id={runId} />}
      </Drawer>
    </>
  );
}

function metric(r: Row) {
  const m = (r.metrics ?? {}) as Record<string, unknown>;
  const k = String(r.primary_metric ?? '');
  return m[k] == null ? '—' : `${k} ${Number(m[k]).toFixed(4)}`;
}

function delta(v: unknown, r: Row) {
  if (typeof v !== 'number') return '—';
  const better = r.higher_is_better ? v > 0 : v < 0;
  return <Typography.Text type={v === 0 ? undefined : better ? 'success' : 'danger'}>{v > 0 ? '+' : ''}{v.toFixed(4)}</Typography.Text>;
}

function RunDetail({ id }: { id: string }) {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['me-eval-run', id], queryFn: () => call.get<Row>('model', `/admin/evaluations/runs/${id}`) });
  const r = q.data;
  if (!r) return null;
  const metrics = (r.metrics ?? {}) as Record<string, unknown>;
  return (
    <>
      <PageHeader title={`${r.model_name} ${r.model_version}`} />
      <Descriptions size="small" column={3} bordered style={{ marginBottom: 16 }}>
        {Object.entries(metrics).map(([k, v]) => (
          <Descriptions.Item key={k} label={k}>{String(v)}</Descriptions.Item>
        ))}
      </Descriptions>
      <Table<Row>
        size="small"
        rowKey="ord"
        dataSource={(r.results as Row[]) ?? []}
        pagination={{ pageSize: 20 }}
        columns={['ord', 'score', 'latency_ms', 'error', 'output'].map((c) => ({
          key: c,
          dataIndex: c,
          title: t(`field.${c}`, c),
          render: (v: unknown) => cell(c, v),
        }))}
      />
    </>
  );
}
