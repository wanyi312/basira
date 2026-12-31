import type { Row } from '@basira/api';
import { ActionButton, PageHeader } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Drawer, Input, Space, Table, Tag } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { cell, ConfigTable } from '../../components/ConfigTable';

interface ArchiveList {
  enabled: boolean;
  due: string[];
  items: Row[];
}

/**
 * 审计归档（安全审计员，第 7 章）：满在线保留期的月份经校验后导出到对象锁定的归档桶，再从在线库移除。
 * 查看归档时先恢复（核对文件摘要和每条记录的哈希），恢复的副本 7 天后自动清除；看不到本人的操作。
 */
export default function Archives() {
  const { t } = useTranslation('admin');
  const [month, setMonth] = useState<string | null>(null);
  const list = useQuery({ queryKey: ['audit-archives'], queryFn: () => call.get<ArchiveList>('audit', '/archives') });
  return (
    <>
      {list.data && !list.data.enabled && <Alert type="warning" showIcon message={t('archives.disabled')} style={{ marginBottom: 12 }} />}
      <ConfigTable
        title={t('archives.title')}
        sub={t('archives.sub')}
        queryKey={['audit-archives', 'items']}
        load={async () => (await call.get<ArchiveList>('audit', '/archives')).items}
        rowKey="month"
        columns={['month', 'status', 'rows', 'restored_rows', 'retain_until', 'archived_at', 'error']}
        extra={
          <Space>
            {(list.data?.due ?? []).length > 0 && <Tag color="orange">{t('archives.due', { months: list.data?.due.join(', ') })}</Tag>}
            <ActionButton
              label={t('archives.run')}
              reason="required"
              description={t('archives.runImpact')}
              disabledReason={list.data && !list.data.enabled ? t('archives.disabled') : null}
              onSubmit={(_v, key) => call.post('audit', '/archives/run', {}, key)}
              onDone={() => list.refetch()}
            />
          </Space>
        }
        actions={[
          {
            label: t('archives.restore'),
            reason: 'required',
            show: (r) => r.status === 'ARCHIVED',
            description: () => t('archives.restoreImpact'),
            run: (r, _v, key) => call.post('audit', `/archives/${r.month}/restore`, {}, key),
            onDone: () => list.refetch(),
          },
          {
            label: t('archives.view'),
            direct: true,
            write: false,
            show: (r) => Number(r.restored_rows ?? 0) > 0,
            run: async (r) => setMonth(String(r.month)),
          },
        ]}
      />
      <Drawer open={month != null} width={960} title={t('archives.records', { month })} onClose={() => setMonth(null)} destroyOnHidden>
        {month && <Restored month={month} />}
      </Drawer>
    </>
  );
}

function Restored({ month }: { month: string }) {
  const { t } = useTranslation('admin');
  const [actor, setActor] = useState('');
  const [action, setAction] = useState('');
  const q = useQuery({
    queryKey: ['audit-archive-records', month, actor, action],
    queryFn: () => call.get<Row[]>('audit', `/archives/${month}/records`, { actor_id: actor || undefined, action: action || undefined, limit: 500 }),
  });
  const cols = ['occurred_at', 'service', 'actor_id', 'org_id', 'action', 'object_type', 'object_id', 'outcome'];
  return (
    <>
      <PageHeader title="" extra={
        <Space>
          <Input.Search allowClear placeholder={t('field.actor_id')} onSearch={setActor} style={{ width: 180 }} />
          <Input.Search allowClear placeholder={t('field.action')} onSearch={setAction} style={{ width: 200 }} />
        </Space>
      } />
      <Table<Row>
        size="small"
        rowKey={(r) => `${r.chain_id}:${r.seq}`}
        loading={q.isLoading}
        dataSource={q.data ?? []}
        pagination={{ pageSize: 50 }}
        columns={cols.map((c) => ({ key: c, dataIndex: c, title: t(`field.${c}`, c), render: (v: unknown) => cell(c, v) }))}
      />
    </>
  );
}
