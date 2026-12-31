import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { useQuery } from '@tanstack/react-query';
import { App, Form, Input, Select, Switch } from 'antd';
import { useState } from 'react';
import { ActionButton } from '@basira/ui';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';
import { call } from '../../api';
import { ContactFields, contactActions } from '../../components/contact';
import { ConfigTable, type RowAction } from '../../components/ConfigTable';
import { useShowPassword } from '../../components/result';

export const PLATFORM_ROLES = ['SYS_ADMIN', 'SEC_ADMIN', 'SEC_AUDITOR'];

/**
 * 账号（6.4）：系统管理员创建、停用、解锁、重置双因素；安全管理员授予平台角色、指定公共数据管理员。
 * 初始密码只显示一次。
 */
export default function Accounts() {
  const { t } = useTranslation('admin');
  const nav = useNavigate();
  const showPassword = useShowPassword();
  const { message } = App.useApp();
  const [org, setOrg] = useState<string | undefined>();
  const orgs = useQuery({ queryKey: ['iam-orgs'], queryFn: () => call.get<Row[]>('iam', '/orgs') });
  const can = {
    create: usePerm('iam.account:create'),
    disable: usePerm('iam.account:disable'),
    unlock: usePerm('iam.account:unlock'),
    mfa: usePerm('iam.mfa:reset-admin'),
    grant: usePerm('iam.role:grant-platform'),
    sessions: usePerm('iam.session:revoke'),
  };
  const active = (r: Row) => r.status !== 'DISABLED';
  const canContact = usePerm('iam.account:contact');
  const actions: RowAction[] = [];
  if (can.disable)
    actions.push({
      label: t('accounts.disable'),
      danger: true,
      reason: 'required',
      show: active,
      description: (r) => t('accounts.disableImpact', { name: `${r.employee_no} ${r.display_name}` }),
      run: (r, _v, key) => call.post('iam', `/accounts/${r.id}/disable`, {}, key),
    });
  if (can.unlock)
    actions.push({ label: t('accounts.unlock'), reason: 'required', show: (r) => r.status === 'LOCKED' || Number(r.source_locks ?? 0) > 0, run: (r, _v, key) => call.post('iam', `/accounts/${r.id}/unlock`, {}, key) });
  if (can.mfa)
    actions.push({
      label: t('accounts.resetMfa'),
      reason: 'required',
      // 安全管理员只能重置三员和组织管理员；普通账号由本组织的组织管理员重置
      show: (r) => active(r) && (r.account_type === 'PLATFORM' || r.org_admin === true),
      description: (r) => t('accounts.resetMfaImpact', { name: `${r.employee_no} ${r.display_name}` }),
      // 须第二人确认（评审 Z05）：这里只提交申请，确认后在“凭据重置”页执行
      run: (r, _v, key) => call.post('iam', `/accounts/${r.id}/reset-mfa`, {}, key),
      onDone: () => {
        message.success(t('credentialResets.requested'));
        nav('/credential-resets');
      },
    });
  if (can.grant)
    actions.push({
      label: t('accounts.platformRole'),
      reason: 'required',
      show: (r) => r.org_id === 'PLATFORM' && active(r),
      description: (r) => t('accounts.platformRoleImpact', { name: `${r.employee_no} ${r.display_name}` }),
      fields: () => (
        <Form.Item name="role" label={t('field.role')} rules={[{ required: true }]}>
          <Select options={PLATFORM_ROLES.map((r) => ({ value: r, label: t(`role.${r}`) }))} />
        </Form.Item>
      ),
      run: (r, v, key) => call.put('iam', `/accounts/${r.id}/platform-roles`, { role: v.role }, key),
    });
  if (canContact) actions.push(...contactActions(t, '/accounts', true));
  if (can.sessions) actions.push({ label: t('accounts.sessions'), direct: true, write: false, run: async (r) => nav(`/sessions?account_id=${r.id}`) });
  return (
    <ConfigTable
      title={t('accounts.title')}
      queryKey={['iam-accounts', org ?? 'all']}
      load={() => call.get<Row[]>('iam', '/accounts', { org_id: org })}
      columns={['employee_no', 'display_name', 'org_id', 'account_type', 'status', 'phone', 'email', 'last_login_at']}
      extra={
        <>
          <Select allowClear placeholder={t('field.org_id')} style={{ width: 200 }} value={org} onChange={setOrg} options={(orgs.data ?? []).map((o) => ({ value: String(o.id), label: String(o.name) }))} />
          {can.grant && <Curators />}
        </>
      }
      create={
        can.create
          ? {
              label: t('accounts.create'),
              initialValues: { mfa_required: true },
              fields: (
                <>
                  <Form.Item name="org_id" label={t('field.org_id')} rules={[{ required: true }]}>
                    <Select options={[{ value: 'PLATFORM', label: t('accounts.platformOrg') }, { value: 'PUBLIC', label: t('accounts.publicOrg') }, ...(orgs.data ?? []).map((o) => ({ value: String(o.id), label: String(o.name) }))]} />
                  </Form.Item>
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
              run: (v, key) => call.post('iam', '/accounts', v, key),
              onDone: showPassword,
            }
          : undefined
      }
      actions={actions}
    />
  );
}

/** 指定公共数据管理员（整组替换）。 */
function Curators() {
  const { t } = useTranslation('admin');
  const accounts = useQuery({ queryKey: ['iam-accounts', 'PUBLIC'], queryFn: () => call.get<Row[]>('iam', '/accounts', { org_id: 'PUBLIC' }) });
  return (
    <ActionButtonCurators
      options={(accounts.data ?? []).map((a) => ({ value: String(a.id), label: `${a.employee_no} ${a.display_name}` }))}
      label={t('accounts.curators')}
    />
  );
}

function ActionButtonCurators({ options, label }: { options: { value: string; label: string }[]; label: string }) {
  const { t } = useTranslation('admin');
  return (
    <ActionButton
      label={label}
      reason="required"
      description={t('accounts.curatorsImpact')}
      fields={() => (
        <Form.Item name="account_ids" label={t('accounts.curators')} rules={[{ required: true }]}>
          <Select mode="multiple" optionFilterProp="label" options={options} />
        </Form.Item>
      )}
      onSubmit={(v, key) => call.put('iam', '/public-curators', { account_ids: v.account_ids }, key)}
    />
  );
}
