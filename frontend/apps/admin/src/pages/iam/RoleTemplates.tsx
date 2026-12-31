import type { Row } from '@basira/api';
import { useQuery } from '@tanstack/react-query';
import { Alert, Form, Input, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';
import { PermissionPicker, templateOptions, type Perm } from '../../components/PermissionPicker';

const list = (v: unknown) => (Array.isArray(v) ? v.map(String) : []);

/** 角色模板（安全管理员）：修改后同步到各组织由模板生成的预置角色，自定义角色不受影响。 */
export default function RoleTemplates() {
  const { t } = useTranslation('admin');
  const perms = useQuery({ queryKey: ['iam-permissions'], queryFn: () => call.get<Perm[]>('iam', '/permissions') });
  return (
    <ConfigTable
      title={t('roleTemplates.title')}
      sub={t('roleTemplates.sub')}
      queryKey={['iam-role-templates']}
      load={() => call.get<Row[]>('iam', '/role-templates')}
      columns={[
        { key: 'code', render: (v) => <Typography.Text code dir="ltr">{String(v)}</Typography.Text> },
        'name',
        { key: 'permissions', render: (v) => t('perms.count', { count: list(v).length }) },
        {
          key: 'excluded',
          render: (v) =>
            list(v).length ? (
              <Space wrap size={4}>{list(v).map((c) => <Tag key={c} dir="ltr">{c}</Tag>)}</Space>
            ) : (
              '—'
            ),
        },
        'version',
      ]}
      actions={[
        {
          label: t('edit'),
          description: (r) => (
            <Alert type="warning" showIcon message={t('roleTemplates.impact', { name: String(r.name) })} />
          ),
          initialValues: (r) => ({ name: r.name, permissions: list(r.permissions) }),
          fields: (r) => (
            <>
              <Form.Item name="name" label={t('field.name')} rules={[{ required: true, whitespace: true, max: 64 }]}>
                <Input />
              </Form.Item>
              <Form.Item name="permissions" label={t('field.permissions')}>
                <PermissionPicker options={templateOptions(perms.data ?? [], String(r.code), t('roleTemplates.orgAdminOnly'))} />
              </Form.Item>
            </>
          ),
          run: (r, v, key) =>
            call.put('iam', `/role-templates/${r.id}`, { expected_version: r.version, name: v.name, permissions: v.permissions ?? [] }, key),
        },
      ]}
    />
  );
}
