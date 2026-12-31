import type { Row } from '@basira/api';
import { useQuery } from '@tanstack/react-query';
import { usePerm } from '@basira/auth';
import { ActionButton } from '@basira/ui';
import { Form, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/** 会话（6.4 安全管理员）：查看某账号当前有效的会话并强制下线。 */
export default function Sessions() {
  const { t } = useTranslation('admin');
  const [params, setParams] = useSearchParams();
  const account = params.get('account_id') ?? undefined;
  const revokeAll = usePerm('iam.session:revoke-all');
  const orgs = useQuery({ queryKey: ['iam-orgs'], queryFn: () => call.get<Row[]>('iam', '/orgs'), enabled: revokeAll });
  const accounts = useQuery({ queryKey: ['iam-accounts', 'all'], queryFn: () => call.get<Row[]>('iam', '/accounts') });
  return (
    <ConfigTable
      title={t('sessions.title')}
      sub={t('sessions.sub')}
      queryKey={['iam-sessions', account]}
      load={() => (account ? call.get<Row[]>('iam', '/sessions', { account_id: account }) : Promise.resolve([]))}
      columns={['id', 'client_ip', 'user_agent', 'created_at', 'last_active_at', 'expires_at', 'delegation_id']}
      extra={
        <>
        {revokeAll && (
          <ActionButton
            label={t('sessions.revokeAll')}
            reason="required"
            button={{ danger: true }}
            description={t('sessions.revokeAllImpact')}
            fields={() => (
              <Form.Item name="org_id" label={t('field.org_id')} extra={t('sessions.revokeAllScope')}>
                <Select allowClear options={(orgs.data ?? []).map((o) => ({ value: String(o.id), label: String(o.name) }))} />
              </Form.Item>
            )}
            onSubmit={(v, key) => call.post('iam', '/sessions/revoke-all', { reason: v.reason, org_id: v.org_id ?? null }, key)}
          />
        )}
        <Select
          showSearch
          optionFilterProp="label"
          placeholder={t('sessions.pick')}
          style={{ width: 280 }}
          value={account}
          onChange={(v) => setParams(v ? { account_id: v } : {})}
          options={(accounts.data ?? []).map((a) => ({ value: String(a.id), label: `${a.employee_no} ${a.display_name}` }))}
        />
        </>
      }
      actions={[
        {
          label: t('sessions.revoke'),
          danger: true,
          reason: 'required',
          description: (r) => t('sessions.revokeImpact', { ip: String(r.client_ip ?? '') }),
          run: (r, _v, key) => call.post('iam', `/sessions/${r.id}/revoke`, {}, key),
        },
      ]}
    />
  );
}
