import type { Row } from '@basira/api';
import { JsonView, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Card, DatePicker, Table } from 'antd';
import type { Dayjs } from 'dayjs';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/** 用量与健康状态（6.4）：按组织、能力、提供方汇总调用次数和错误；提供方熔断、积压和工作进程。 */
export default function Usage() {
  const { t } = useTranslation('admin');
  const [range, setRange] = useState<[Dayjs | null, Dayjs | null] | null>(null);
  const health = useQuery({ queryKey: ['me-health'], queryFn: () => call.get<Row>('model', '/admin/health'), refetchInterval: 30_000 });
  const h = health.data ?? {};
  return (
    <>
      <ConfigTable
        title={t('usage.title')}
        queryKey={['me-usage', range?.[0]?.toISOString(), range?.[1]?.toISOString()]}
        rowKey="_k"
        load={async () =>
          (await call.get<Row[]>('model', '/admin/usage', { from: range?.[0]?.toISOString(), to: range?.[1]?.toISOString() })).map((r, i) => ({ ...r, _k: i }))
        }
        columns={['org_id', 'capability', 'provider_id', 'calls', 'units', 'errors']}
        extra={<DatePicker.RangePicker showTime value={range} onChange={(v) => setRange(v as [Dayjs | null, Dayjs | null] | null)} />}
      />
      <Card title={t('usage.health')} size="small" style={{ marginBlockStart: 16 }} loading={health.isLoading}>
        <Table
          size="small"
          rowKey="id"
          pagination={false}
          dataSource={(h.providers as Row[]) ?? []}
          columns={[
            { title: t('field.name'), dataIndex: 'name' },
            { title: t('field.capability'), dataIndex: 'capability' },
            { title: t('field.network'), dataIndex: 'network' },
            { title: t('field.status'), dataIndex: 'status', render: (v) => <StatusTag value={String(v)} /> },
            { title: t('field.breaker'), dataIndex: 'breaker', render: (v) => <StatusTag value={String(v)} color={v === 'OPEN' ? 'red' : v === 'HALF_OPEN' ? 'orange' : 'green'} /> },
          ]}
        />
        <JsonView value={{ backlog: h.backlog, workers: h.workers }} maxHeight={240} />
      </Card>
    </>
  );
}
