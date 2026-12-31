import { errorText, PageHeader } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Flex, Input, Select, Table, Tag, Typography } from 'antd';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import type { Perm } from '../../components/PermissionPicker';

/** 权限点目录（安全管理员）：各服务注册的全部权限点，只读。 */
export default function Permissions() {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['iam-permissions'], queryFn: () => call.get<Perm[]>('iam', '/permissions') });
  const [text, setText] = useState('');
  const [service, setService] = useState<string | undefined>();
  const services = useMemo(() => [...new Set((q.data ?? []).map((p) => p.service))].sort(), [q.data]);
  const rows = useMemo(() => {
    const n = text.trim().toLowerCase();
    return (q.data ?? []).filter(
      (p) => (!service || p.service === service) && (!n || p.code.toLowerCase().includes(n) || p.name.toLowerCase().includes(n)),
    );
  }, [q.data, text, service]);
  const yes = (v?: boolean) => (v ? '✓' : '—');
  return (
    <>
      <PageHeader title={t('perms.title')} sub={t('perms.sub')} />
      {q.error && <Alert type="error" showIcon message={errorText(q.error)} style={{ marginBlockEnd: 12 }} />}
      <Flex gap={8} wrap style={{ marginBlockEnd: 12 }}>
        <Input.Search allowClear placeholder={t('perms.search')} value={text} onChange={(e) => setText(e.target.value)} style={{ width: 280 }} />
        <Select allowClear placeholder={t('field.service')} value={service} onChange={setService} style={{ width: 200 }}
          options={services.map((s) => ({ value: s, label: s }))} />
        <Typography.Text type="secondary" style={{ alignSelf: 'center' }}>{t('perms.count', { count: rows.length })}</Typography.Text>
      </Flex>
      <Table<Perm>
        size="middle"
        rowKey="code"
        loading={q.isLoading}
        dataSource={rows}
        scroll={{ x: true }}
        pagination={{ pageSize: 50, hideOnSinglePage: true }}
        columns={[
          { key: 'code', dataIndex: 'code', title: t('field.code'), render: (v: string) => <Typography.Text code dir="ltr">{v}</Typography.Text> },
          { key: 'name', dataIndex: 'name', title: t('field.name'), render: (v: string) => <span dir="auto">{v}</span> },
          { key: 'service', dataIndex: 'service', title: t('field.service') },
          { key: 'scope', dataIndex: 'scope', title: t('field.scope'), render: (v: string) => <Tag>{t(`perms.scope.${v}`, { defaultValue: v })}</Tag> },
          { key: 'org_grantable', dataIndex: 'org_grantable', title: t('field.org_grantable'), render: yes },
          { key: 'sensitive', dataIndex: 'sensitive', title: t('perms.sensitive'), render: (v: boolean) => (v ? <Tag color="orange">{t('perms.sensitive')}</Tag> : '—') },
          { key: 'deprecated', dataIndex: 'deprecated', title: t('field.deprecated'), render: (v: boolean) => (v ? <Tag>{t('field.deprecated')}</Tag> : '—') },
        ]}
      />
    </>
  );
}
