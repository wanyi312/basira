import { type Row } from '@basira/api';
import { DateTime, JsonView, PageHeader, StatusTag, useUrlParam } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Segmented, Table } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';
import { biz } from '../biz';

/** 融合任务（任务中心）：本组织最近的素材融合记录。 */
export default function FusionTasks() {
  const { t } = useTranslation('wb');
  const [status = 'ALL', setStatus] = useUrlParam('status', 'ALL');
  const q = useQuery({
    queryKey: ['fusion-tasks', status],
    queryFn: () => biz.get<Row[]>('/tasks', { status: status === 'ALL' ? undefined : status, limit: 100 }),
    refetchInterval: 15_000,
  });
  return (
    <>
      <PageHeader
        title={t('fusion.title')}
        extra={<Segmented value={status} onChange={(v) => setStatus(String(v))} options={['ALL', 'RUNNING', 'SUCCEEDED', 'FAILED'].map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />}
      />
      <Table<Row>
        rowKey={(r) => String(r.id)}
        loading={q.isLoading}
        dataSource={q.data ?? []}
        expandable={{ expandedRowRender: (r) => <JsonView value={{ stats: r.stats, error: r.error }} /> }}
        columns={[
          { title: t('fusion.asset'), render: (_, r) => <Link to={`/assets/${String(r.asset_id)}`}><bdi>{String(r.asset_id)}</bdi></Link> },
          { title: t('fusion.task'), render: (_, r) => <bdi>{String(r.task_id ?? '')}</bdi> },
          { title: t('common:field.status'), render: (_, r) => <StatusTag value={String(r.status)} /> },
          { title: t('fusion.attempts'), dataIndex: 'attempts', width: 80 },
          { title: t('common:field.updatedAt'), render: (_, r) => <DateTime value={r.updated_at as string} /> },
        ]}
      />
    </>
  );
}
