import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { ActionButton, DateTime, errorText, JsonView, PageHeader, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button, DatePicker, Drawer, Form, Input, Radio, Select, Space, Table, Tabs, Typography } from 'antd';
import type { Dayjs } from 'dayjs';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';

interface Criteria {
  from?: string;
  to?: string;
  actor_id?: string;
  action?: string;
  object_type?: string;
  object_id?: string;
  trace_id?: string;
  outcome?: string;
  org_id?: string;
}

/** 表单值 → 检索条件（空值去掉；时间转 ISO）。 */
export function toCriteria(v: Record<string, unknown>): Criteria {
  const out: Record<string, string> = {};
  const range = v.range as [Dayjs | null, Dayjs | null] | undefined;
  if (range?.[0]) out.from = range[0].toISOString();
  if (range?.[1]) out.to = range[1].toISOString();
  for (const k of ['actor_id', 'action', 'object_type', 'object_id', 'trace_id', 'outcome', 'org_id']) {
    const s = typeof v[k] === 'string' ? (v[k] as string).trim() : '';
    if (s) out[k] = s;
  }
  return out;
}

/**
 * 审计检索（6.4）：按时间、账号、操作、对象、trace_id 检索；查看一条记录和同一请求的完整记录；导出。
 * 可见范围由后端按调用人决定（平台、审计员、本组织）。
 */
export default function Records() {
  const { t } = useTranslation('admin');
  const canExport = usePerm('audit.log:export');
  const platform = usePerm('audit.log:read-platform');
  const [form] = Form.useForm();
  const [criteria, setCriteria] = useState<Criteria | null>(null);
  const [pages, setPages] = useState<{ items: Row[]; next?: string | null }>({ items: [] });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [shown, setShown] = useState<string | null>(null);
  const [trace, setTrace] = useState<string | null>(null);
  const [exportId, setExportId] = useState<string | null>(null);

  const search = async (c: Criteria, cursor?: string | null) => {
    setBusy(true);
    setError(null);
    try {
      const r = await call.post<{ items: Row[]; next_cursor?: string | null }>('audit', '/records:search', { ...c, limit: 50, cursor: cursor ?? undefined });
      setPages((p) => ({ items: cursor ? [...p.items, ...r.items] : r.items, next: r.next_cursor }));
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <PageHeader
        title={t('records.title')}
        extra={
          canExport && criteria && (
            <ActionButton
              label={t('records.export')}
              reason="optional"
              description={t('records.exportImpact')}
              initialValues={{ format: 'JSONL' }}
              fields={() => (
                <Form.Item name="format" label={t('field.format')}>
                  <Radio.Group options={['JSONL', 'CSV'].map((f) => ({ value: f, label: f }))} />
                </Form.Item>
              )}
              onSubmit={(v, key) => call.post<Row>('audit', '/exports', { ...criteria, format: v.format, note: v.reason }, key)}
              onDone={(r) => setExportId(String((r as Row).id))}
            />
          )
        }
      />
      <Form
        form={form}
        layout="inline"
        onFinish={(v) => {
          const c = toCriteria(v);
          setCriteria(c);
          void search(c);
        }}
        style={{ rowGap: 8, marginBlockEnd: 16 }}
      >
        <Form.Item name="range"><DatePicker.RangePicker showTime /></Form.Item>
        <Form.Item name="actor_id"><Input placeholder={t('field.actor_id')} dir="ltr" allowClear /></Form.Item>
        <Form.Item name="action"><Input placeholder={t('field.action')} dir="ltr" allowClear /></Form.Item>
        <Form.Item name="object_type"><Input placeholder={t('field.object_type')} dir="ltr" allowClear style={{ width: 140 }} /></Form.Item>
        <Form.Item name="object_id"><Input placeholder={t('field.object_id')} dir="ltr" allowClear /></Form.Item>
        <Form.Item name="trace_id"><Input placeholder="trace_id" dir="ltr" allowClear /></Form.Item>
        {platform && <Form.Item name="org_id"><Input placeholder={t('field.org_id')} dir="ltr" allowClear style={{ width: 140 }} /></Form.Item>}
        <Form.Item name="outcome">
          <Select allowClear placeholder={t('field.outcome')} style={{ width: 120 }} options={['SUCCESS', 'FAILURE', 'DENIED'].map((o) => ({ value: o, label: t(`common:status.${o}`, { defaultValue: o }) }))} />
        </Form.Item>
        <Button type="primary" htmlType="submit" loading={busy}>{t('records.search')}</Button>
      </Form>
      {error ? <Alert type="error" showIcon message={errorText(error)} style={{ marginBlockEnd: 12 }} /> : null}
      <Table<Row>
        size="small"
        rowKey="audit_id"
        loading={busy && !pages.items.length}
        dataSource={pages.items}
        pagination={false}
        scroll={{ x: true }}
        onRow={(r) => ({ onClick: () => setShown(String(r.audit_id)), style: { cursor: 'pointer' } })}
        columns={[
          { title: t('field.occurred_at'), dataIndex: 'occurred_at', render: (v) => <DateTime value={String(v)} /> },
          { title: t('field.service'), dataIndex: 'service' },
          { title: t('field.actor_id'), dataIndex: 'actor_id', render: (v) => <span dir="ltr">{String(v ?? '')}</span> },
          { title: t('field.action'), dataIndex: 'action', render: (v) => <Typography.Text code dir="ltr">{String(v)}</Typography.Text> },
          { title: t('field.object'), render: (_, r) => <span dir="ltr">{`${r.object_type ?? ''}/${r.object_id ?? ''}`}</span> },
          { title: t('field.outcome'), dataIndex: 'outcome', render: (v) => <StatusTag value={String(v)} color={v === 'SUCCESS' ? 'green' : 'red'} /> },
          { title: 'trace_id', dataIndex: 'trace_id', render: (v) => v ? <Button type="link" size="small" onClick={(e) => { e.stopPropagation(); setTrace(String(v)); }}>{String(v).slice(-8)}</Button> : null },
        ]}
      />
      {pages.next && (
        <Button block style={{ marginBlockStart: 12 }} loading={busy} onClick={() => criteria && void search(criteria, pages.next)}>
          {t('records.more')}
        </Button>
      )}
      <Drawer width={640} open={!!shown} onClose={() => setShown(null)} title={t('records.detail')}>
        {shown && <RecordDetail id={shown} onTrace={setTrace} />}
      </Drawer>
      <Drawer width={820} open={!!trace} onClose={() => setTrace(null)} title={`trace ${trace ?? ''}`}>
        {trace && <Trace id={trace} />}
      </Drawer>
      <Drawer width={480} open={!!exportId} onClose={() => setExportId(null)} title={t('records.exportStatus')}>
        {exportId && <ExportStatus id={exportId} />}
      </Drawer>
    </>
  );
}

function RecordDetail({ id, onTrace }: { id: string; onTrace: (t: string) => void }) {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['au-record', id], queryFn: () => call.get<Row>('audit', `/records/${id}`) });
  if (q.error) return <Alert type="error" showIcon message={errorText(q.error)} />;
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      {q.data?.trace_id ? <Button onClick={() => onTrace(String(q.data!.trace_id))}>{t('records.trace')}</Button> : null}
      <JsonView value={q.data ?? {}} maxHeight={10_000} />
    </Space>
  );
}

function Trace({ id }: { id: string }) {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['au-trace', id], queryFn: () => call.get<Row[]>('audit', `/traces/${id}`) });
  return (
    <Tabs
      items={[
        {
          key: 'list',
          label: t('records.timeline'),
          children: (
            <Table
              size="small"
              rowKey="audit_id"
              loading={q.isLoading}
              dataSource={q.data ?? []}
              pagination={false}
              expandable={{ expandedRowRender: (r) => <JsonView value={r} /> }}
              columns={[
                { title: t('field.occurred_at'), dataIndex: 'occurred_at', render: (v) => <DateTime value={String(v)} /> },
                { title: t('field.service'), dataIndex: 'service' },
                { title: t('field.action'), dataIndex: 'action' },
                { title: t('field.outcome'), dataIndex: 'outcome' },
              ]}
            />
          ),
        },
      ]}
    />
  );
}

function ExportStatus({ id }: { id: string }) {
  const { t } = useTranslation('admin');
  const q = useQuery({
    queryKey: ['au-export', id],
    queryFn: () => call.get<Row>('audit', `/exports/${id}`),
    refetchInterval: (s) => (['QUEUED', 'RUNNING'].includes(String(s.state.data?.status)) ? 3000 : false),
  });
  const d = q.data;
  return (
    <Space direction="vertical">
      <StatusTag value={String(d?.status ?? 'QUEUED')} />
      {d?.download_url ? (
        <a href={String(d.download_url)} rel="noopener noreferrer">{t('records.download')}</a>
      ) : null}
      {d?.file_sha256 ? <Typography.Text code copyable dir="ltr">{String(d.file_sha256)}</Typography.Text> : null}
      {d?.expired ? <Alert type="warning" message={t('records.expired')} /> : null}
    </Space>
  );
}
