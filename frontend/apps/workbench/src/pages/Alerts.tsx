import { type Alert } from '@basira/api';
import { DateTime, PageHeader, SeverityTag, StatusTag, useUrlParam } from '@basira/ui';
import { useRealtimeEvent, useSubscription } from '@basira/realtime';
import { useQuery } from '@tanstack/react-query';
import { useEffect, useRef } from 'react';
import { Select, Space, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';
import { biz } from '../biz';

export const ALERT_STATUSES = ['NEW', 'ACKNOWLEDGED', 'INVESTIGATING', 'CONFIRMED', 'ESCALATED', 'FALSE_POSITIVE', 'REOPENED', 'CLOSED'];
const SEVERITIES = ['critical', 'high', 'medium', 'low'];

/** 告警列表（6.1）：按状态、级别筛选；按到期时间显示是否超时。 */
export default function Alerts() {
  const { t } = useTranslation('wb');
  const [status, setStatus] = useUrlParam('status');
  const [severity, setSeverity] = useUrlParam('severity');
  const q = useQuery({
    queryKey: ['alerts', status, severity],
    queryFn: () => biz.get<Alert[]>('/alerts', { status, severity, limit: 200 }),
    refetchInterval: 30_000,
  });
  // 新告警和状态变化的推送：稍等片刻再刷新列表（同一批推送只刷新一次）
  useSubscription('alerts');
  const timer = useRef(0);
  const refresh = () => {
    window.clearTimeout(timer.current);
    timer.current = window.setTimeout(() => void q.refetch(), 1000);
  };
  useRealtimeEvent('alert.feed', refresh);
  useRealtimeEvent('alert.status', refresh);
  useEffect(() => () => window.clearTimeout(timer.current), []);
  const now = Date.now();
  return (
    <>
      <PageHeader
        title={t('alerts.title')}
        extra={
          <Space>
            <Select allowClear aria-label={t('common:field.status')} placeholder={t('common:field.status')} style={{ width: 160 }} value={status} onChange={setStatus}
              options={ALERT_STATUSES.map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />
            <Select allowClear aria-label={t('alerts.severity')} placeholder={t('alerts.severity')} style={{ width: 120 }} value={severity} onChange={setSeverity}
              options={SEVERITIES.map((s) => ({ value: s, label: t(`common:severity.${s}`) }))} />
          </Space>
        }
      />
      <Table<Alert>
        rowKey="id"
        rowClassName={(a) => `basira-sev basira-sev-${a.severity}`}
        loading={q.isLoading}
        dataSource={q.data ?? []}
        columns={[
          { title: t('alerts.severity'), width: 100, render: (_, a) => <SeverityTag value={a.severity} /> },
          { title: t('common:field.title'), render: (_, a) => <Link to={`/alerts/${a.id}`}><span dir="auto">{a.title}</span></Link> },
          { title: t('common:field.status'), width: 130, render: (_, a) => <><StatusTag value={a.status} />{a.pending_approval && <Tag color="purple">{t('alerts.pendingApproval')}</Tag>}</> },
          { title: t('alerts.hits'), dataIndex: 'hit_count', width: 100 },
          { title: t('alerts.lastHit'), width: 170, render: (_, a) => <DateTime value={a.last_hit_at} /> },
          {
            title: t('alerts.due'),
            width: 190,
            render: (_, a) =>
              a.sla_due_at ? (
                <Space>
                  <DateTime value={a.sla_due_at} />
                  {!['CLOSED', 'FALSE_POSITIVE'].includes(a.status) && Date.parse(a.sla_due_at) < now && <Tag color="red">{t('alerts.overdue')}</Tag>}
                </Space>
              ) : null,
          },
        ]}
      />
    </>
  );
}
