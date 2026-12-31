import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { useQuery } from '@tanstack/react-query';
import { Form, Select, Tabs } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable, type RowAction } from '../../components/ConfigTable';

/** 外部交付（6.4 组织管理员）：收到的跨组织授权指定接收人；撤销本组织发出的授权。 */
export default function Grants() {
  const { t } = useTranslation('admin');
  const assign = usePerm('ntf.grant:assign');
  const revoke = usePerm('ntf.grant:revoke');
  const readOut = usePerm('ntf.grant:read-out');
  const accounts = useQuery({ queryKey: ['iam-org-accounts'], queryFn: () => call.get<Row[]>('iam', '/org/accounts'), enabled: assign });
  const active = (r: Row) => r.status === 'ACTIVE';
  const inActions: RowAction[] = assign
    ? [{
        label: t('grants.assign'),
        show: active,
        description: (r) => t('grants.assignImpact', { title: String(r.title) }),
        fields: () => (
          <Form.Item name="account_ids" label={t('grants.recipients')} rules={[{ required: true }]}>
            <Select mode="multiple" optionFilterProp="label"
              options={(accounts.data ?? []).filter((a) => a.status === 'ACTIVE').map((a) => ({ value: String(a.id), label: `${a.employee_no} ${a.display_name}` }))} />
          </Form.Item>
        ),
        run: (r, v, key) => call.post('ntf', `/grants/${r.id}/recipients`, { account_ids: v.account_ids }, key),
      }]
    : [];
  const outActions: RowAction[] = revoke
    ? [{
        label: t('grants.revoke'),
        danger: true,
        reason: 'required',
        show: active,
        description: (r) => t('grants.revokeImpact', { title: String(r.title), org: String(r.target_org_id) }),
        run: (r, v, key) => call.post('ntf', `/grants/${r.id}/revoke`, { reason: v.reason }, key),
      }]
    : [];
  const cols = ['title', 'report_id', 'status', 'expires_at', 'created_at'];
  return (
    <Tabs
      items={[
        { key: 'in', label: t('grants.in'), children: <ConfigTable title={t('grants.in')} queryKey={['grants', 'in']} load={() => call.get<Row[]>('ntf', '/grants', { direction: 'in' })} columns={['org_id', ...cols]} actions={inActions} /> },
        ...(readOut || revoke
          ? [{ key: 'out', label: t('grants.out'), children: <ConfigTable title={t('grants.out')} queryKey={['grants', 'out']} load={() => call.get<Row[]>('ntf', '/grants', { direction: 'out' })} columns={['target_org_id', ...cols]} actions={outActions} /> }]
          : []),
      ]}
    />
  );
}
