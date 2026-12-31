import type { Row } from '@basira/api';
import { usePerm, useSession } from '@basira/auth';
import { StatusTag } from '@basira/ui';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable, type RowAction } from '../../components/ConfigTable';
import { useShowPassword } from '../../components/result';

/**
 * 管理员凭据重置（评审 Z05）：安全管理员在“账号”页提交申请 → 系统管理员或安全审计员确认
 * → 申请人执行，新的一次性密码只显示一次。确认人不能是申请人或被重置的账号（后端校验）。
 */
export default function CredentialResets() {
  const { t } = useTranslation('admin');
  const me = useSession((s) => s.me);
  const showPassword = useShowPassword();
  const can = { request: usePerm('iam.mfa:reset-admin'), confirm: usePerm('iam.mfa:reset-confirm') };
  const mine = (r: Row) => r.requested_by === me?.account_id;
  const actions: RowAction[] = [];
  if (can.confirm)
    for (const approve of [true, false])
      actions.push({
        label: t(approve ? 'credentialResets.approve' : 'credentialResets.reject'),
        danger: !approve,
        reason: 'required',
        show: (r) => r.status === 'PENDING' && !mine(r) && r.account_id !== me?.account_id,
        description: (r) => t('credentialResets.impact', { name: `${r.employee_no} ${r.display_name}`, reason: String(r.reason ?? '') }),
        run: (r, _v, key) => call.post('iam', `/accounts/credential-resets/${r.id}/decide`, { approve }, key),
      });
  if (can.request) {
    actions.push({
      label: t('credentialResets.execute'),
      reason: 'required',
      show: (r) => r.status === 'APPROVED' && mine(r),
      description: (r) => t('accounts.resetMfaImpact', { name: `${r.employee_no} ${r.display_name}` }),
      run: (r, _v, key) => call.post('iam', `/accounts/credential-resets/${r.id}/execute`, {}, key),
      onDone: showPassword,
    });
    actions.push({
      label: t('credentialResets.cancel'),
      danger: true,
      reason: 'optional',
      show: (r) => (r.status === 'PENDING' || r.status === 'APPROVED') && mine(r),
      run: (r, _v, key) => call.post('iam', `/accounts/credential-resets/${r.id}/cancel`, {}, key),
    });
  }
  return (
    <ConfigTable
      title={t('credentialResets.title')}
      sub={t('credentialResets.sub')}
      queryKey={['iam-credential-resets']}
      load={() => call.get<Row[]>('iam', '/accounts/credential-resets')}
      columns={[
        'employee_no',
        'display_name',
        'org_id',
        'requester_name',
        'reason',
        { key: 'status', render: (v) => <StatusTag value={String(v)} /> },
        'decider_name',
        'expires_at',
        'created_at',
      ]}
      actions={actions}
    />
  );
}
