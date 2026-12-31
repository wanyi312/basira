import type { Row } from '@basira/api';
import { DateTime, errorText, PageHeader, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Card, Progress, Space, Table, Tag, Tooltip, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';

const n = (v: unknown) => (typeof v === 'number' ? v : Number(v ?? 0));

/** 并发占用：批量 + 页面 / 有效上限；被限流临时下调时显示配置值。 */
function Load({ r }: { r: Row }) {
  const { t } = useTranslation('admin');
  const limit = n(r.effective_concurrency);
  const running = n(r.running);
  const pct = limit > 0 ? Math.min(100, Math.round((running / limit) * 100)) : 0;
  return (
    <Tooltip title={t('capacity.loadHint', { pipeline: n(r.running_pipeline), interactive: n(r.running_interactive) })}>
      <Space direction="vertical" size={0} style={{ minWidth: 140 }}>
        <span>
          {running} / {limit}
          {limit < n(r.concurrency) && (
            <Typography.Text type="warning"> {t('capacity.lowered', { configured: n(r.concurrency) })}</Typography.Text>
          )}
        </span>
        <Progress percent={pct} size="small" showInfo={false} status={pct >= 100 ? 'exception' : 'normal'} />
      </Space>
    </Tooltip>
  );
}

function perMinute(used: unknown, limit: unknown) {
  return limit == null ? `${n(used)}` : `${n(used)} / ${n(limit)}`;
}

/**
 * 模型容量（4.5）：每个提供方的并发占用、每分钟请求数和令牌数、限流冷却；每个能力因模型繁忙排队的步骤。
 * 积压超过阈值时系统管理员会收到通知（每小时一次）。
 */
export default function Capacity() {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['me-capacity'], queryFn: () => call.get<Row>('model', '/admin/capacity'), refetchInterval: 10_000 });
  const d = q.data ?? {};
  const th = (d.thresholds ?? {}) as Row;
  const caps = ((d.capabilities as Row[]) ?? []).filter((c) => n(c.waiting) > 0 || n(c.skipped_busy_24h) > 0);
  const over = (c: Row) => n(c.waiting) >= n(th.backlog_alert_steps) || n(c.oldest_wait_s) >= n(th.backlog_alert_age_s);
  return (
    <>
      <PageHeader title={t('capacity.title')} sub={t('capacity.sub', { reserve: n(th.interactive_reserve_percent) })} />
      {q.error && <Alert type="error" showIcon message={errorText(q.error)} style={{ marginBlockEnd: 12 }} />}
      <Card size="small" title={t('capacity.backlog')} style={{ marginBlockEnd: 16 }} loading={q.isLoading}>
        {caps.length === 0 ? (
          <Typography.Text type="secondary">{t('capacity.noBacklog')}</Typography.Text>
        ) : (
          <Table<Row>
            size="small"
            rowKey="capability"
            pagination={false}
            dataSource={caps}
            columns={[
              { title: t('field.capability'), dataIndex: 'capability' },
              {
                title: t('capacity.waiting'),
                dataIndex: 'waiting',
                render: (v, r) => (over(r) ? <Tag color="red">{n(v)}</Tag> : n(v)),
              },
              {
                title: t('capacity.oldest'),
                dataIndex: 'oldest_wait_s',
                render: (v) => (v == null ? '—' : t('capacity.minutes', { count: Math.floor(n(v) / 60) })),
              },
              { title: t('capacity.skipped'), dataIndex: 'skipped_busy_24h' },
            ]}
          />
        )}
      </Card>
      <Table<Row>
        size="middle"
        rowKey="id"
        loading={q.isLoading}
        pagination={false}
        scroll={{ x: true }}
        dataSource={(d.providers as Row[]) ?? []}
        columns={[
          { title: t('field.capability'), dataIndex: 'capability' },
          { title: t('field.name'), dataIndex: 'name', render: (v) => <span dir="auto">{String(v)}</span> },
          { title: t('field.usage'), dataIndex: 'usage', render: (v) => t(`capacity.usage.${String(v)}`, { defaultValue: String(v) }) },
          { title: t('capacity.load'), key: 'load', render: (_, r) => <Load r={r} /> },
          { title: t('capacity.rpm'), key: 'rpm', render: (_, r) => perMinute(r.rpm_used, r.rpm_limit) },
          { title: t('capacity.tpm'), key: 'tpm', render: (_, r) => perMinute(r.tpm_used, r.tpm_limit) },
          {
            title: t('capacity.cooldown'),
            dataIndex: 'cooldown_until',
            render: (v) => (v ? <Tag color="orange"><DateTime value={String(v)} seconds /></Tag> : '—'),
          },
          { title: t('capacity.throttled'), dataIndex: 'throttled_24h' },
          { title: t('field.status'), dataIndex: 'status', render: (v) => <StatusTag value={String(v)} /> },
          {
            title: t('field.breaker'),
            dataIndex: 'breaker',
            render: (v) => <StatusTag value={String(v)} color={v === 'OPEN' ? 'red' : v === 'HALF_OPEN' ? 'orange' : 'green'} />,
          },
        ]}
      />
    </>
  );
}
