import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { useQuery } from '@tanstack/react-query';
import { Form, Input, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable, type RowAction } from '../../components/ConfigTable';

/** 组织（6.4 系统管理员）：开通、停用；安全管理员设立组织管理员。 */
export default function Orgs() {
  const { t } = useTranslation('admin');
  const grant = usePerm('iam.role:grant-platform');
  const create = usePerm('iam.org:create');
  const disable = usePerm('iam.org:disable');
  const accounts = useQuery({ queryKey: ['iam-accounts', 'all'], queryFn: () => call.get<Row[]>('iam', '/accounts'), enabled: grant });
  const actions: RowAction[] = [];
  if (disable)
    actions.push({
      label: t('orgs.disable'),
      danger: true,
      reason: 'required',
      show: (r) => r.status === 'ACTIVE',
      description: (r) => t('orgs.disableImpact', { name: String(r.name) }),
      run: (r, _v, key) => call.post('iam', `/orgs/${r.id}/disable`, {}, key),
    });
  if (disable)
    actions.push({
      label: t('orgs.archive'),
      danger: true,
      reason: 'required',
      show: (r) => r.status === 'DISABLED' && r.type !== 'PUBLIC' && r.type !== 'PLATFORM',
      description: (r) => t('orgs.archiveImpact', { name: String(r.name) }),
      run: (r, _v, key) => call.post('iam', `/orgs/${r.id}/archive`, {}, key),
    });
  if (grant)
    actions.push({
      label: t('orgs.admins'),
      reason: 'required',
      description: (r) => t('orgs.adminsImpact', { name: String(r.name) }),
      fields: (r) => (
        <Form.Item name="account_ids" label={t('orgs.adminAccounts')} rules={[{ required: true }]}>
          <Select
            mode="multiple"
            optionFilterProp="label"
            options={(accounts.data ?? []).filter((a) => a.org_id === r.id && a.status === 'ACTIVE').map((a) => ({ value: String(a.id), label: `${a.employee_no} ${a.display_name}` }))}
          />
        </Form.Item>
      ),
      run: (r, v, key) => call.put('iam', `/orgs/${r.id}/org-admins`, { account_ids: v.account_ids }, key),
    });
  return (
    <ConfigTable
      title={t('orgs.title')}
      queryKey={['iam-orgs']}
      load={() => call.get<Row[]>('iam', '/orgs')}
      columns={['id', 'name', 'type', 'status', 'archived_at']}
      create={
        create
          ? {
              label: t('orgs.create'),
              fields: (
                <Form.Item name="name" label={t('field.name')} rules={[{ required: true, max: 128 }]}>
                  <Input />
                </Form.Item>
              ),
              run: (v, key) => call.post('iam', '/orgs', { name: v.name }, key),
            }
          : undefined
      }
      actions={actions}
    />
  );
}
