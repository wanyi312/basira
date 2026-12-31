import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { useQuery } from '@tanstack/react-query';
import { Form, Input, InputNumber, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable, type RowAction } from '../../components/ConfigTable';
import type { Perm } from '../../components/PermissionPicker';
import { useShowSecret } from '../../components/secret';

/**
 * 服务客户端（系统管理员维护、安全管理员授权）：各服务和外部工作节点的身份。密钥只在创建、轮换后显示一次；
 * 轮换时旧密钥在宽限期内仍可使用，便于滚动更新。
 */
export default function ServiceClients() {
  const { t } = useTranslation('admin');
  const showSecret = useShowSecret();
  const manage = usePerm('iam.service-client:manage');
  const grant = usePerm('iam.service-client:grant');
  const perms = useQuery({ queryKey: ['iam-permissions'], queryFn: () => call.get<Perm[]>('iam', '/permissions'), enabled: grant });
  const actions: RowAction[] = [];
  if (manage) {
    actions.push({
      label: t('serviceClients.rotate'),
      danger: true,
      reason: 'required',
      description: () => t('serviceClients.rotateImpact'),
      initialValues: () => ({ grace_hours: 24 }),
      fields: () => (
        <Form.Item name="grace_hours" label={t('serviceClients.graceHours')} rules={[{ required: true }]}>
          <InputNumber min={0} max={168} />
        </Form.Item>
      ),
      run: (r, v, key) => call.post('iam', `/service-clients/${r.id}/rotate-secret`, { grace_hours: v.grace_hours }, key),
      onDone: showSecret,
    });
    actions.push({
      label: t('serviceClients.disable'),
      danger: true,
      reason: 'required',
      show: (r) => r.status === 'ACTIVE',
      description: (r) => t('serviceClients.disableImpact', { id: String(r.id) }),
      run: (r, _v, key) => call.post('iam', `/service-clients/${r.id}/disable`, {}, key),
    });
    actions.push({
      label: t('serviceClients.enable'),
      reason: 'required',
      show: (r) => r.status === 'DISABLED',
      run: (r, _v, key) => call.post('iam', `/service-clients/${r.id}/enable`, {}, key),
    });
  }
  if (grant)
    actions.push({
      label: t('serviceClients.permissions'),
      reason: 'required',
      description: () => t('serviceClients.permissionsImpact'),
      initialValues: (r) => ({ permissions: r.permissions ?? [] }),
      fields: () => (
        <Form.Item name="permissions" label={t('serviceClients.permissions')}>
          <Select
            mode="multiple"
            optionFilterProp="label"
            options={(perms.data ?? []).filter((p) => !p.deprecated).map((p) => ({ value: p.code, label: `${p.code} ${p.name}` }))}
          />
        </Form.Item>
      ),
      run: (r, v, key) => call.put('iam', `/service-clients/${r.id}/permissions`, { expected_version: r.version, permissions: v.permissions ?? [] }, key),
    });
  return (
    <ConfigTable
      title={t('serviceClients.title')}
      sub={t('serviceClients.sub')}
      queryKey={['iam-service-clients']}
      load={() => call.get<Row[]>('iam', '/service-clients')}
      columns={['id', 'description', 'status', 'permissions', 'secret_rotated_at', 'prev_valid_until', 'last_token_at']}
      create={
        manage
          ? {
              label: t('serviceClients.create'),
              reason: 'required',
              fields: (
                <>
                  <Form.Item name="id" label="client_id" rules={[{ required: true, pattern: /^[a-z][a-z0-9-]{2,47}$/ }]} extra={t('serviceClients.idHint')}>
                    <Input dir="ltr" />
                  </Form.Item>
                  <Form.Item name="description" label={t('field.description')} rules={[{ max: 200 }]}>
                    <Input />
                  </Form.Item>
                </>
              ),
              run: (v, key) => call.post('iam', '/service-clients', { id: v.id, description: v.description }, key),
              onDone: showSecret,
            }
          : undefined
      }
      actions={actions}
    />
  );
}
