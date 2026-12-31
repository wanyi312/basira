import type { Row as ApiRow } from '@basira/api';
import { hasPerm, useSession } from '@basira/auth';
import { ActionButton, DateTime, errorText, JsonView, PageHeader, StatusTag } from '@basira/ui';
import { useQueries, useQuery } from '@tanstack/react-query';
import { Alert, Badge, Button, Descriptions, Drawer, Empty, Flex, Segmented, Space, Table, Tooltip, Typography } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call, type Svc } from '../../api';

/** 提供死信接口的服务及其权限点（各服务 permissions.yml 中的 <域>.dead-letter:manage）。 */
export const DLT_SERVICES: { svc: Svc; perm: string }[] = [
  { svc: 'biz', perm: 'biz.dead-letter:manage' },
  { svc: 'data', perm: 'data.dead-letter:manage' },
  { svc: 'model', perm: 'me.dead-letter:manage' },
  { svc: 'ntf', perm: 'ntf.dead-letter:manage' },
];

interface DltList {
  counts: Record<string, number>;
  items: ApiRow[];
}

/** 异常类名只显示最后一段。 */
export function shortClass(fqcn?: unknown): string {
  const s = typeof fqcn === 'string' ? fqcn : '';
  return s.slice(s.lastIndexOf('.') + 1) || '—';
}

/** 消息内容是 JSON 时格式化显示。 */
export function parsePayload(s?: unknown): unknown {
  if (typeof s !== 'string') return s;
  try {
    return JSON.parse(s);
  } catch {
    return s;
  }
}

function Detail({ svc, id }: { svc: Svc; id: number }) {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['dlt-one', svc, id], queryFn: () => call.get<ApiRow>(svc, `/admin/dead-letters/${id}`) });
  if (q.error) return <Alert type="error" showIcon message={errorText(q.error)} />;
  const d = q.data;
  if (!d) return null;
  return (
    <Flex vertical gap={16}>
      <Descriptions column={1} size="small" bordered>
        <Descriptions.Item label={t('dlt.topic')}><span dir="ltr">{`${d.original_topic} [${d.original_partition ?? '?'}] @${d.original_offset ?? '?'}`}</span></Descriptions.Item>
        <Descriptions.Item label={t('dlt.group')}><span dir="ltr">{String(d.consumer_group)}</span></Descriptions.Item>
        <Descriptions.Item label={t('field.status')}><StatusTag value={String(d.status)} /></Descriptions.Item>
        <Descriptions.Item label={t('dlt.exception')}><span dir="ltr">{String(d.exception_class ?? '—')}</span></Descriptions.Item>
        <Descriptions.Item label={t('dlt.message')}><span dir="auto">{String(d.exception_message ?? '—')}</span></Descriptions.Item>
        {d.last_replay_error ? <Descriptions.Item label={t('dlt.lastReplayError')}><span dir="ltr">{String(d.last_replay_error)}</span></Descriptions.Item> : null}
        {d.note ? <Descriptions.Item label={t('dlt.note')}><span dir="auto">{String(d.note)}</span></Descriptions.Item> : null}
      </Descriptions>
      <div>
        <Typography.Title level={5}>{t('dlt.headers')}</Typography.Title>
        <JsonView value={d.headers} />
      </div>
      <div>
        <Typography.Title level={5}>{t('dlt.payload')}</Typography.Title>
        <JsonView value={parsePayload(d.payload)} maxHeight={400} />
      </div>
      {d.stacktrace ? (
        <div>
          <Typography.Title level={5}>{t('dlt.stacktrace')}</Typography.Title>
          <pre dir="ltr" style={{ maxHeight: 300, overflow: 'auto', fontSize: 12, background: 'rgba(0,0,0,0.04)', padding: 8 }}>{String(d.stacktrace)}</pre>
        </div>
      ) : null}
    </Flex>
  );
}

interface OutboxView {
  stats: Record<string, number>;
  items: ApiRow[];
}

/**
 * 本服务未发出的事件（评审 Z58）：消息队列不可用时事件留在 outbox 中一直重试，不会丢失；
 * 只有消息本身有问题（如超过大小上限）时为 FAILED，查明原因后可以重发。
 */
function Outbox({ svc }: { svc: Svc }) {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['outbox', svc], queryFn: () => call.get<OutboxView>(svc, '/admin/outbox', { limit: 100 }) });
  const st = q.data?.stats ?? {};
  const failed = Number(st.FAILED ?? 0);
  return (
    <div style={{ marginBlockStart: 24 }}>
      <Flex align="center" justify="space-between" wrap gap={8}>
        <Typography.Title level={5} style={{ margin: 0 }}>{t('dlt.outbox.title')}</Typography.Title>
        <ActionButton
          label={t('dlt.outbox.retry')}
          button={{ size: 'small' }}
          disabledReason={failed === 0 ? t('dlt.outbox.none') : null}
          reason="required"
          description={t('dlt.outbox.retryImpact', { count: failed })}
          onSubmit={(_v, k) => call.post(svc, '/admin/outbox:retry', {}, k)}
          onDone={() => void q.refetch()}
        />
      </Flex>
      <Typography.Paragraph type="secondary">{t('dlt.outbox.sub')}</Typography.Paragraph>
      {q.error && <Alert type="error" showIcon message={errorText(q.error)} style={{ marginBlockEnd: 12 }} />}
      <Descriptions size="small" bordered column={{ xs: 1, md: 3 }} style={{ marginBlockEnd: 12 }}>
        <Descriptions.Item label={t('dlt.outbox.pending')}>{Number(st.PENDING ?? 0)}</Descriptions.Item>
        <Descriptions.Item label={t('dlt.outbox.failed')}>{failed}</Descriptions.Item>
        <Descriptions.Item label={t('dlt.outbox.oldest')}>{t('dlt.outbox.minutes', { count: Math.floor(Number(st.oldest_pending_seconds ?? 0) / 60) })}</Descriptions.Item>
      </Descriptions>
      <Table<ApiRow>
        size="small"
        rowKey={(r) => String(r.id)}
        loading={q.isLoading}
        dataSource={q.data?.items ?? []}
        pagination={{ pageSize: 10, hideOnSinglePage: true }}
        scroll={{ x: true }}
        columns={[
          { key: 'created_at', dataIndex: 'created_at', title: t('field.created_at'), render: (v: string) => <DateTime value={v} /> },
          { key: 'topic', dataIndex: 'topic', title: t('dlt.topic'), render: (v: string) => <span dir="ltr">{v}</span> },
          { key: 'status', dataIndex: 'status', title: t('field.status'), render: (v: string) => <StatusTag value={v} /> },
          { key: 'attempts', dataIndex: 'attempts', title: t('dlt.attempts') },
          { key: 'last_error', dataIndex: 'last_error', title: t('dlt.message'), render: (v: string) => <Typography.Text type="secondary" ellipsis style={{ maxWidth: 360 }} dir="ltr">{v ?? '—'}</Typography.Text> },
        ]}
      />
    </div>
  );
}

/** 死信（系统管理员）：各服务消费失败、重试用尽的消息。查明原因修复后重放；无法修复的丢弃并写明原因。 */
export default function DeadLetters() {
  const { t } = useTranslation('admin');
  const perms = useSession((s) => s.me?.permissions);
  const allowed = DLT_SERVICES.filter((s) => hasPerm(perms, s.perm));
  const [svc, setSvc] = useState<Svc | undefined>(allowed[0]?.svc);
  const [status, setStatus] = useState<string>('NEW');
  const [shown, setShown] = useState<number | null>(null);
  const counts = useQueries({
    queries: allowed.map((s) => ({
      queryKey: ['dlt', s.svc, 'NEW'],
      queryFn: () => call.get<DltList>(s.svc, '/admin/dead-letters', { status: 'NEW', limit: 1 }),
    })),
  });
  const q = useQuery({
    queryKey: ['dlt', svc, status],
    enabled: !!svc,
    queryFn: () => call.get<DltList>(svc!, '/admin/dead-letters', { status: status === 'ALL' ? undefined : status, limit: 200 }),
  });
  const refresh = () => {
    void q.refetch();
    counts.forEach((c) => void c.refetch());
  };
  if (!svc) return <Empty />;
  const isNew = (r: ApiRow) => r.status === 'NEW';
  return (
    <>
      <PageHeader title={t('dlt.title')} sub={t('dlt.sub')} extra={<Button onClick={refresh}>{t('dlt.refresh')}</Button>} />
      <Flex gap={16} wrap style={{ marginBlockEnd: 12 }}>
        <Segmented
          value={svc}
          onChange={(v) => setSvc(v as Svc)}
          options={allowed.map((s, i) => ({
            value: s.svc,
            label: (
              <Space size={6}>
                {t(`dlt.svc.${s.svc}`)}
                <Badge count={counts[i]?.data?.counts?.NEW ?? 0} size="small" />
              </Space>
            ),
          }))}
        />
        <Segmented value={status} onChange={(v) => setStatus(String(v))}
          options={['NEW', 'REPLAYED', 'DISCARDED', 'ALL'].map((s) => ({ value: s, label: t(`dlt.status.${s}`) }))} />
      </Flex>
      {q.error && <Alert type="error" showIcon message={errorText(q.error)} style={{ marginBlockEnd: 12 }} />}
      <Table<ApiRow>
        size="middle"
        rowKey={(r) => String(r.id)}
        loading={q.isLoading}
        dataSource={q.data?.items ?? []}
        scroll={{ x: true }}
        pagination={{ pageSize: 20, hideOnSinglePage: true }}
        onRow={(r) => ({ onClick: () => setShown(Number(r.id)), style: { cursor: 'pointer' } })}
        columns={[
          { key: 'failed_at', dataIndex: 'failed_at', title: t('dlt.failedAt'), render: (v: string) => <DateTime value={v} /> },
          { key: 'original_topic', dataIndex: 'original_topic', title: t('dlt.topic'), render: (v: string) => <span dir="ltr">{v}</span> },
          { key: 'consumer_group', dataIndex: 'consumer_group', title: t('dlt.group'), render: (v: string) => <span dir="ltr">{v}</span> },
          { key: 'org_id', dataIndex: 'org_id', title: t('field.org_id'), render: (v: string) => (v ? <span dir="ltr">{v}</span> : '—') },
          {
            key: 'exception_class',
            dataIndex: 'exception_class',
            title: t('dlt.exception'),
            render: (v: string, r) => (
              <Tooltip title={String(r.exception_message ?? '')}>
                <Typography.Text code dir="ltr">{shortClass(v)}</Typography.Text>
                <Typography.Text type="secondary" ellipsis style={{ maxWidth: 260, marginInlineStart: 6 }} dir="auto">{String(r.exception_message ?? '')}</Typography.Text>
              </Tooltip>
            ),
          },
          { key: 'replay_attempts', dataIndex: 'replay_attempts', title: t('dlt.attempts') },
          { key: 'status', dataIndex: 'status', title: t('field.status'), render: (v: string) => <StatusTag value={v} /> },
          {
            key: '_actions',
            title: t('actions'),
            render: (_, r) =>
              isNew(r) ? (
                <Space onClick={(e) => e.stopPropagation()}>
                  <ActionButton
                    label={t('dlt.replay')}
                    button={{ size: 'small' }}
                    description={t('dlt.replayImpact', { topic: String(r.original_topic) })}
                    onSubmit={(_v, k) => call.post(svc, `/admin/dead-letters/${r.id}/replay`, {}, k)}
                    onDone={refresh}
                  />
                  <ActionButton
                    label={t('dlt.discard')}
                    button={{ size: 'small', danger: true }}
                    reason="required"
                    reasonLabel={t('dlt.note')}
                    description={t('dlt.discardImpact')}
                    onSubmit={(v, k) => call.post(svc, `/admin/dead-letters/${r.id}/discard`, { note: v.reason }, k)}
                    onDone={refresh}
                  />
                </Space>
              ) : null,
          },
        ]}
      />
      <Outbox svc={svc} />
      <Drawer width={640} open={shown != null} onClose={() => setShown(null)} title={t('detail')} destroyOnClose>
        {shown != null && <Detail svc={svc} id={shown} />}
      </Drawer>
    </>
  );
}
