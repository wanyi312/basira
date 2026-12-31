import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { nameOf } from '@basira/i18n';
import { useQuery } from '@tanstack/react-query';
import { Form, Input, Select, Space, Switch, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ContactFields, contactActions } from '../../components/contact';
import { ConfigTable, type RowAction } from '../../components/ConfigTable';
import { useShowPassword } from '../../components/result';

/** PostgreSQL 数组经 JDBC 可能以字符串 "{a,b}" 返回。 */
export function roleIds(v: unknown): string[] {
  if (Array.isArray(v)) return v.map(String);
  if (typeof v === 'string') return v.replace(/^\{|\}$/g, '').split(',').filter(Boolean);
  if (v && typeof v === 'object' && Array.isArray((v as { array?: unknown }).array)) return (v as { array: string[] }).array;
  return [];
}

/** 本组织账号（6.4 组织管理员）：创建、停用、重置密码、分配角色。 */
export default function OrgAccounts() {
  const { t, i18n } = useTranslation('admin');
  const showPassword = useShowPassword();
  const can = {
    create: usePerm('iam.org-account:create'),
    disable: usePerm('iam.org-account:disable'),
    reset: usePerm('iam.org-account:reset'),
    grant: usePerm('iam.org-role:grant'),
  };
  const roles = useQuery({ queryKey: ['iam-org-roles'], queryFn: () => call.get<Row[]>('iam', '/org/roles') });
  const roleName = (id: string) => {
    const r = (roles.data ?? []).find((x) => x.id === id);
    if (!r) return id;
    return typeof r.name === 'object' && r.name ? nameOf(r.name as Record<string, string>, i18n.language, String(r.code)) : String(r.name ?? r.code);
  };
  const active = (r: Row) => r.status !== 'DISABLED';
  const canRead = usePerm('iam.org-account:read');
  const actions: RowAction[] = canRead ? contactActions(t, '/org/accounts', can.create) : [];
  if (can.grant)
    actions.push({
      label: t('orgAccounts.roles'),
      reason: 'required',
      show: active,
      initialValues: (r) => ({ role_ids: roleIds(r.roles) }),
      fields: () => (
        <Form.Item name="role_ids" label={t('field.roles')}>
          <Select mode="multiple" optionFilterProp="label" options={(roles.data ?? []).filter((r) => r.status !== 'DISABLED').map((r) => ({ value: String(r.id), label: roleName(String(r.id)) }))} />
        </Form.Item>
      ),
      run: (r, v, key) => call.put('iam', `/org/accounts/${r.id}/roles`, { role_ids: v.role_ids ?? [] }, key),
    });
  if (can.reset)
    actions.push({
      label: t('orgAccounts.reset'),
      reason: 'required',
      show: active,
      description: (r) => t('orgAccounts.resetImpact', { name: `${r.employee_no} ${r.display_name}` }),
      run: (r, _v, key) => call.post('iam', `/org/accounts/${r.id}/reset-password`, {}, key),
      onDone: showPassword,
    });
  if (can.disable)
    actions.push({
      label: t('accounts.disable'),
      danger: true,
      reason: 'required',
      show: active,
      description: (r) => t('accounts.disableImpact', { name: `${r.employee_no} ${r.display_name}` }),
      run: (r, _v, key) => call.post('iam', `/org/accounts/${r.id}/disable`, {}, key),
    });
  return (
    <ConfigTable
      title={t('orgAccounts.title')}
      queryKey={['iam-org-accounts']}
      load={() => call.get<Row[]>('iam', '/org/accounts')}
      columns={[
        'employee_no',
        'display_name',
        'status',
        { key: 'roles', render: (v) => <Space wrap size={4}>{roleIds(v).map((id) => <Tag key={id}>{roleName(id)}</Tag>)}</Space> },
        'phone',
        'email',
        'last_login_at',
      ]}
      create={
        can.create
          ? {
              label: t('accounts.create'),
              initialValues: { mfa_required: false },
              fields: (
                <>
                  <Form.Item name="employee_no" label={t('field.employee_no')} rules={[{ required: true, max: 32 }]}>
                    <Input dir="ltr" />
                  </Form.Item>
                  <Form.Item name="display_name" label={t('field.display_name')} rules={[{ required: true, max: 64 }]}>
                    <Input />
                  </Form.Item>
                  <Form.Item name="mfa_required" label={t('field.mfa_required')} valuePropName="checked">
                    <Switch />
                  </Form.Item>
                  <ContactFields t={t} />
                </>
              ),
              run: (v, key) => call.post('iam', '/org/accounts', v, key),
              onDone: showPassword,
            }
          : undefined
      }
      actions={actions}
    />
  );
}
