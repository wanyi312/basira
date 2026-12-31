import { ActionButton, DateTime, PageHeader, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Card, Descriptions, Space, Table } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';

interface Backlog {
  target: string;
  kind: string;
  pending: number;
  max_attempts: number;
  oldest: string | null;
}

interface Status {
  elasticsearch: boolean;
  neo4j: boolean;
  backlog: Backlog[];
}

/**
 * 检索与图遍历投影（数据/知识服务）：PostgreSQL 是唯一的事实来源，Elasticsearch、Neo4j 是可重建的投影。
 * 这里看积压、失败重试，以及在索引损坏或映射变化后发起全量重建。
 */
export default function Projections() {
  const { t } = useTranslation('admin');
  const s = useQuery({
    queryKey: ['data-projections'],
    queryFn: () => call.get<Status>('data', '/admin/projections'),
    refetchInterval: 10_000,
  });
  const stuck = (s.data?.backlog ?? []).some((b) => b.max_attempts >= 5);
  const rebuild = (target: 'es' | 'neo4j', enabled: boolean | undefined, name: string) => (
    <ActionButton
      label={t('projections.rebuild', { name })}
      description={t('projections.rebuildImpact', { name })}
      reason="required"
      disabledReason={enabled ? null : t('projections.disabled')}
      button={{ danger: true }}
      onSubmit={(v, key) => call.post('data', '/admin/projections/rebuild', { target, reason: v.reason }, key)}
      onDone={() => void s.refetch()}
    />
  );
  return (
    <>
      <PageHeader title={t('projections.title')} sub={t('projections.sub')} />
      {stuck && <Alert type="warning" showIcon style={{ marginBlockEnd: 12 }} message={t('projections.stuck')} />}
      <Card size="small" style={{ marginBlockEnd: 12 }}>
        <Descriptions size="small" column={2}>
          <Descriptions.Item label="Elasticsearch">
            <StatusTag value={s.data?.elasticsearch ? 'ENABLED' : 'DISABLED'} color={s.data?.elasticsearch ? 'green' : 'default'} />
          </Descriptions.Item>
          <Descriptions.Item label="Neo4j">
            <StatusTag value={s.data?.neo4j ? 'ENABLED' : 'DISABLED'} color={s.data?.neo4j ? 'green' : 'default'} />
          </Descriptions.Item>
        </Descriptions>
        <Space style={{ marginBlockStart: 8 }}>
          {rebuild('es', s.data?.elasticsearch, 'Elasticsearch')}
          {rebuild('neo4j', s.data?.neo4j, 'Neo4j')}
        </Space>
      </Card>
      <Table<Backlog>
        size="small"
        rowKey={(r) => `${r.target}-${r.kind}`}
        loading={s.isLoading}
        dataSource={s.data?.backlog ?? []}
        pagination={false}
        locale={{ emptyText: t('projections.empty') }}
        columns={[
          { title: t('projections.target'), dataIndex: 'target', width: 120 },
          { title: t('projections.kind'), dataIndex: 'kind', width: 140 },
          { title: t('projections.pending'), dataIndex: 'pending', width: 120 },
          {
            title: t('projections.attempts'),
            dataIndex: 'max_attempts',
            width: 140,
            render: (v: number) => <StatusTag value={String(v)} color={v >= 5 ? 'red' : v > 0 ? 'orange' : undefined} />,
          },
          { title: t('projections.oldest'), render: (_, r) => (r.oldest ? <DateTime value={r.oldest} /> : '—') },
        ]}
      />
    </>
  );
}
