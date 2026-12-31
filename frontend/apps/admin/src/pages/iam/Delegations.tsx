import type { Row } from '@basira/api';
import { openDelegatedWorkbench, usePerm, useSession } from '@basira/auth';
import { App } from 'antd';
import { WORKBENCH_ORIGIN } from '../../config';
import { StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Form, Input, InputNumber, Select, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable, type RowAction } from '../../components/ConfigTable';

/** 代管可申请的资源（与业务权限点的资源部分一致）。 */
export const DELEGATION_RESOURCES = ['biz.report', 'biz.alert', 'biz.assessment', 'biz.approval', 'biz.process', 'biz.watchlist', 'source.asset', 'ntf.grant'];

/**
 * 代管访问（6.4）：系统管理员申请；安全管理员审核；目标组织管理员同意；双方均可撤销。
 * 先审核后同意，顺序由后端状态机保证。
 */
export default function Delegations() {
  const { t } = useTranslation('admin');
  const me = useSession((s) => s.me);
  const can = { request: usePerm('iam.delegation:request'), review: usePerm('iam.delegation:review'), approve: usePerm('iam.delegation:approve') };
  const orgs = useQuery({ queryKey: ['iam-orgs'], queryFn: () => call.get<Row[]>('iam', '/orgs'), enabled: can.request });
  const decide = (path: 'review' | 'approve', approve: boolean): RowAction => ({
    label: t(approve ? `delegations.${path}Yes` : `delegations.${path}No`),
    danger: !approve,
    reason: 'required',
    show: (r) => r.status === (path === 'review' ? 'PENDING_SECURITY' : 'PENDING_ORG'),
    description: (r) => t('delegations.impact', { org: String(r.target_org_name ?? r.target_org_id), minutes: Number(r.duration_minutes) }),
    run: (r, _v, key) => call.post('iam', `/delegations/${r.id}/${path}`, { approve }, key),
  });
  const { message } = App.useApp();
  const actions: RowAction[] = [];
  // 申请人进入已生效的代管：打开工作台标签页，令牌由本标签页发放（不发 refresh token，到期后重新进入）
  actions.push({
    label: t('delegations.enter'),
    direct: true,
    show: (r) => r.status === 'ACTIVE' && r.requester_id === me?.account_id && !!WORKBENCH_ORIGIN,
    run: async (r) => {
      if (!openDelegatedWorkbench(WORKBENCH_ORIGIN!, String(r.id))) message.warning(t('delegations.popupBlocked'));
    },
  });
  if (can.review) actions.push(decide('review', true), decide('review', false));
  if (can.approve) actions.push(decide('approve', true), decide('approve', false));
  actions.push({
    label: t('delegations.revoke'),
    danger: true,
    reason: 'required',
    show: (r) =>
      (r.status === 'ACTIVE' && (can.approve || can.review)) ||
      (r.requester_id === me?.account_id && ['PENDING_SECURITY', 'PENDING_ORG', 'ACTIVE'].includes(String(r.status))),
    run: (r, _v, key) => call.post('iam', `/delegations/${r.id}/revoke`, {}, key),
  });
  return (
    <ConfigTable
      title={t('delegations.title')}
      sub={t('delegations.sub')}
      queryKey={['iam-delegations']}
      load={() => call.get<Row[]>('iam', '/delegations')}
      columns={[
        'requester_name',
        'target_org_name',
        'reason',
        { key: 'scope', render: (v) => <span dir="ltr">{parseScope(v).join(', ')}</span> },
        { key: 'read_only', render: (v) => (v ? t('delegations.readOnly') : t('delegations.readWrite')) },
        'duration_minutes',
        { key: 'status', render: (v) => <StatusTag value={String(v)} /> },
        'expires_at',
        'created_at',
      ]}
      create={
        can.request
          ? {
              label: t('delegations.request'),
              initialValues: { read_only: true, duration_minutes: 60, resources: [] },
              fields: (
                <>
                  <Form.Item name="target_org_id" label={t('field.target_org_id')} rules={[{ required: true }]}>
                    <Select options={(orgs.data ?? []).map((o) => ({ value: String(o.id), label: String(o.name) }))} />
                  </Form.Item>
                  <Form.Item name="reason" label={t('field.reason')} rules={[{ required: true, max: 500 }]}>
                    <Input.TextArea rows={3} />
                  </Form.Item>
                  <Form.Item name="resources" label={t('field.resources')} rules={[{ required: true }]}>
                    <Select mode="multiple" options={DELEGATION_RESOURCES.map((r) => ({ value: r, label: r }))} />
                  </Form.Item>
                  <Form.Item name="read_only" label={t('field.read_only')} valuePropName="checked">
                    <Switch />
                  </Form.Item>
                  <Form.Item name="duration_minutes" label={t('field.duration_minutes')} rules={[{ required: true }]}>
                    <InputNumber min={5} max={480} />
                  </Form.Item>
                </>
              ),
              run: (v, key) => call.post('iam', '/delegations', v, key),
            }
          : undefined
      }
      actions={actions}
    />
  );
}

function parseScope(v: unknown): string[] {
  try {
    const s = typeof v === 'string' ? JSON.parse(v) : v;
    if (Array.isArray(s)) return s.map(String);
    if (s && typeof s === 'object' && Array.isArray((s as { resources?: unknown }).resources)) return (s as { resources: string[] }).resources;
  } catch {
    /* 原样显示 */
  }
  return v == null ? [] : [String(v)];
}
