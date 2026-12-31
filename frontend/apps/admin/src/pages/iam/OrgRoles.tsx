import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { useQuery } from '@tanstack/react-query';
import { Form, Input, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable, type RowAction } from '../../components/ConfigTable';
import { PermissionPicker, type Perm } from '../../components/PermissionPicker';

const list = (v: unknown) => (Array.isArray(v) ? v.map(String) : []);

/** 与 RoleAdminService 一致：2–32 位大写字母、数字、下划线，以字母开头。 */
export const ROLE_CODE = /^[A-Z][A-Z0-9_]{1,31}$/;

/** 本组织角色（组织管理员）：查看预置角色；新建、修改、停用自定义角色。预置角色由安全管理员通过角色模板维护。 */
export default function OrgRoles() {
  const { t } = useTranslation('admin');
  const canManage = usePerm('iam.org-role:manage');
  const perms = useQuery({ queryKey: ['iam-org-permissions'], queryFn: () => call.get<Perm[]>('iam', '/org/permissions') });
  const options = perms.data ?? [];
  const custom = (r: Row) => r.kind === 'CUSTOM';
  const picker = (
    <Form.Item name="permissions" label={t('field.permissions')} extra={t('orgRoles.grantableHint')}>
      <PermissionPicker options={options} />
    </Form.Item>
  );
  const put = (r: Row, body: Record<string, unknown>, key: string) =>
    call.put('iam', `/org/roles/${encodeURIComponent(String(r.id))}`, { expected_version: r.version, ...body }, key);
  const actions: RowAction[] = canManage
    ? [
        {
          label: t('edit'),
          show: custom,
          initialValues: (r) => ({ name: r.name, permissions: list(r.permissions) }),
          description: (r) => (Number(r.holders) > 0 ? t('orgRoles.editImpact', { count: Number(r.holders) }) : undefined),
          fields: () => (
            <>
              <Form.Item name="name" label={t('field.name')} rules={[{ required: true, whitespace: true, max: 64 }]}>
                <Input />
              </Form.Item>
              {picker}
            </>
          ),
          run: (r, v, key) => put(r, { name: v.name, permissions: v.permissions ?? [] }, key),
        },
        {
          label: t('disable'),
          danger: true,
          show: (r) => custom(r) && r.status === 'ACTIVE',
          description: (r) => t('orgRoles.disableImpact', { name: String(r.name), count: Number(r.holders ?? 0) }),
          run: (r, _v, key) => put(r, { status: 'DISABLED' }, key),
        },
        {
          label: t('enable'),
          show: (r) => custom(r) && r.status === 'DISABLED',
          description: (r) => t('orgRoles.enableImpact', { name: String(r.name) }),
          run: (r, _v, key) => put(r, { status: 'ACTIVE' }, key),
        },
      ]
    : [];
  return (
    <ConfigTable
      title={t('orgRoles.title')}
      sub={t('orgRoles.sub')}
      queryKey={['iam-org-roles']}
      load={() => call.get<Row[]>('iam', '/org/roles')}
      columns={[
        { key: 'code', render: (v) => <Typography.Text code dir="ltr">{String(v)}</Typography.Text> },
        'name',
        { key: 'kind', render: (v) => <Tag color={v === 'CUSTOM' ? 'blue' : undefined}>{t(`orgRoles.kind.${String(v)}`, { defaultValue: String(v) })}</Tag> },
        'status',
        { key: 'permissions', render: (v) => t('perms.count', { count: list(v).length }) },
        'holders',
      ]}
      create={
        canManage
          ? {
              label: t('orgRoles.create'),
              initialValues: { permissions: [] },
              fields: (
                <>
                  <Form.Item name="code" label={t('field.code')} extra={t('orgRoles.codeHint')}
                    normalize={(v: string) => (v ?? '').toUpperCase()}
                    rules={[{ required: true }, { pattern: ROLE_CODE, message: t('orgRoles.codeHint') }]}>
                    <Input dir="ltr" />
                  </Form.Item>
                  <Form.Item name="name" label={t('field.name')} rules={[{ required: true, whitespace: true, max: 64 }]}>
                    <Input />
                  </Form.Item>
                  {picker}
                </>
              ),
              run: (v, key) => call.post('iam', '/org/roles', { code: v.code, name: v.name, permissions: v.permissions ?? [] }, key),
            }
          : undefined
      }
      actions={actions}
    />
  );
}
