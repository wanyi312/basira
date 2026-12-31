import type { Row } from '@basira/api';
import { DateTime, JsonView, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Drawer, Table } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

const EDITABLE = ['name', 'config', 'credential_ref', 'egress_domains', 'schedule_seconds', 'rate_limit_per_min', 'daily_call_limit'];

/** 信源（6.4）：配置、启停、探测、立即采集、采集记录。凭据只填引用名（credential_ref），密钥不经过界面。 */
export default function Sources() {
  const { t } = useTranslation('admin');
  const adapters = useQuery({ queryKey: ['src-adapters'], queryFn: () => call.get<Row[]>('source', '/admin/adapters') });
  const [runsOf, setRunsOf] = useState<Row | null>(null);
  const [probe, setProbe] = useState<unknown>(null);
  // 接口 /admin/adapters 返回 {name, type, mode}；类型必须与适配器一致，否则新建被拒（评审 R2-D20）
  const first = adapters.data?.[0];
  const template = {
    id: '',
    type: String(first?.type ?? 'news'),
    adapter: String(first?.name ?? 'rss'),
    name: '',
    config: {},
    credential_ref: null,
    egress_domains: [],
    schedule_seconds: 900,
    rate_limit_per_min: 30,
    daily_call_limit: null,
    default_reliability: 'C',
    enabled: false,
  };
  return (
    <>
      <ConfigTable
        title={t('sources.title')}
        sub={t('sources.sub', { adapters: (adapters.data ?? []).map((a) => `${String(a.name)} (${String(a.type)})`).join(', ') })}
        queryKey={['src-sources']}
        load={() => call.get<Row[]>('source', '/admin/sources')}
        columns={['id', 'name', 'type', 'adapter', 'mode', 'enabled', 'status', 'last_success_at', 'consecutive_failures', 'next_run_at']}
        create={{ template, run: (v, key) => call.post('source', '/admin/sources', v.body, key) }}
        actions={[
          {
            label: t('edit'),
            json: (r) => ({ ...Object.fromEntries(EDITABLE.map((k) => [k, r[k] ?? null])), default_reliability: r.default_reliability ?? r.reliability }),
            run: (r, v, key) => call.put('source', `/admin/sources/${r.id}`, { ...(v.body as object), version: r.version }, key),
          },
          { label: t('enable'), show: (r) => !r.enabled, reason: 'optional', run: (r, _v, key) => call.post('source', `/admin/sources/${r.id}/enable`, {}, key) },
          { label: t('disable'), danger: true, show: (r) => !!r.enabled, reason: 'required', run: (r, _v, key) => call.post('source', `/admin/sources/${r.id}/disable`, {}, key) },
          { label: t('sources.probe'), direct: true, run: (r, _v, key) => call.post('source', `/admin/sources/${r.id}/probe`, {}, key), onDone: setProbe },
          { label: t('sources.run'), reason: 'optional', show: (r) => !!r.enabled, run: (r, _v, key) => call.post('source', `/admin/sources/${r.id}/run`, {}, key) },
          { label: t('sources.runs'), direct: true, write: false, run: async (r) => setRunsOf(r) },
        ]}
      />
      <Drawer width={720} open={!!runsOf} onClose={() => setRunsOf(null)} title={t('sources.runsOf', { name: String(runsOf?.name ?? '') })}>
        {runsOf && <Runs id={String(runsOf.id)} />}
      </Drawer>
      <Drawer width={480} open={probe != null} onClose={() => setProbe(null)} title={t('sources.probe')}>
        <JsonView value={probe} maxHeight={10_000} />
      </Drawer>
    </>
  );
}

function Runs({ id }: { id: string }) {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['src-runs', id], queryFn: () => call.get<Row[]>('source', `/admin/sources/${id}/runs`, { limit: 50 }) });
  return (
    <Table
      size="small"
      rowKey={(r) => String(r.id ?? r.started_at)}
      loading={q.isLoading}
      dataSource={q.data ?? []}
      expandable={{ expandedRowRender: (r) => <JsonView value={r} /> }}
      columns={[
        { title: t('field.started_at'), dataIndex: 'started_at', render: (v) => <DateTime value={String(v)} /> },
        { title: t('field.outcome'), dataIndex: 'outcome', render: (v) => <StatusTag value={String(v)} /> },
        { title: t('field.items'), render: (_, r) => `${r.new_items ?? 0} / ${r.fetched ?? 0}` },
        { title: 'HTTP', dataIndex: 'http_status' },
        { title: t('field.error'), dataIndex: 'error', ellipsis: true },
      ]}
    />
  );
}
