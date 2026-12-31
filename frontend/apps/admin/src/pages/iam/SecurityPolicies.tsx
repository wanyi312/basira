import { ActionButton, DateTime, errorText, PageHeader } from '@basira/ui';
import { usePerm } from '@basira/auth';
import { useQuery } from '@tanstack/react-query';
import { Alert, Card, Col, Descriptions, Form, InputNumber, Row, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';

export interface Policy {
  key: string;
  value: Record<string, number>;
  version: number;
  updated_by?: string;
  updated_at?: string;
  limits?: Record<string, { min: number; max: number }>;
}

/** 字段顺序与后端 SecurityPolicyAdmin.RULES 一致。 */
export const POLICY_FIELDS: Record<string, string[]> = {
  password: ['min_length', 'min_classes', 'max_age_days', 'history'],
  lockout: ['max_failures', 'lock_minutes'],
  session: ['idle_minutes', 'absolute_hours', 'admin_max_sessions', 'user_max_sessions'],
};

/** 会话策略的组合规则（与后端一致）：空闲超时不能长于会话最长时间。返回错误键或 null。 */
export function policyError(key: string, v: Record<string, number>): string | null {
  if (key === 'session' && v.idle_minutes > v.absolute_hours * 60) return 'policies.idleOverAbsolute';
  return null;
}

/** 安全策略（安全管理员）：密码、登录失败锁定、会话。修改立即生效。管理员强制双因素是固定规则。 */
export default function SecurityPolicies() {
  const { t } = useTranslation('admin');
  const canEdit = usePerm('iam.policy:manage');
  const q = useQuery({ queryKey: ['iam-security-policies'], queryFn: () => call.get<Policy[]>('iam', '/security-policies') });
  const byKey = new Map((q.data ?? []).map((p) => [p.key, p]));
  return (
    <>
      <PageHeader title={t('policies.title')} sub={t('policies.sub')} />
      {q.error && <Alert type="error" showIcon message={errorText(q.error)} style={{ marginBlockEnd: 12 }} />}
      <Row gutter={[16, 16]}>
        {Object.entries(POLICY_FIELDS).map(([key, fields]) => {
          const p = byKey.get(key);
          return (
            <Col key={key} xs={24} lg={12}>
              <Card
                loading={q.isLoading}
                title={t(`policies.${key}.title`)}
                extra={
                  p && canEdit ? (
                    <ActionButton
                      label={t('edit')}
                      button={{ size: 'small' }}
                      description={<Alert type="warning" showIcon message={t('policies.impact')} />}
                      initialValues={p.value}
                      fields={() => (
                        <>
                          {fields.map((f) => {
                            const lim = p.limits?.[f];
                            return (
                              <Form.Item key={f} name={f} label={t(`policies.${key}.${f}`)}
                                extra={lim ? t('policies.range', { min: lim.min, max: lim.max }) : undefined}
                                rules={[{ required: true }, ...(lim ? [{ type: 'number' as const, min: lim.min, max: lim.max }] : [])]}>
                                <InputNumber min={lim?.min} max={lim?.max} precision={0} style={{ width: 160 }} />
                              </Form.Item>
                            );
                          })}
                          {key === 'session' && (
                            <Form.Item noStyle shouldUpdate>
                              {(form) => {
                                const err = policyError(key, form.getFieldsValue() as Record<string, number>);
                                return err ? <Alert type="error" showIcon message={t(err)} /> : null;
                              }}
                            </Form.Item>
                          )}
                        </>
                      )}
                      onSubmit={(v, k) => {
                        const value = Object.fromEntries(fields.map((f) => [f, Number(v[f])]));
                        return call.put('iam', `/security-policies/${key}`, { expected_version: p.version, value }, k);
                      }}
                      onDone={() => void q.refetch()}
                    />
                  ) : null
                }
              >
                {p && (
                  <Descriptions column={1} size="small">
                    {fields.map((f) => (
                      <Descriptions.Item key={f} label={t(`policies.${key}.${f}`)}>
                        {p.value[f] ?? '—'}
                      </Descriptions.Item>
                    ))}
                    <Descriptions.Item label={t('field.updated_at')}>
                      {p.updated_at ? <DateTime value={p.updated_at} /> : '—'}
                      {p.updated_by && <Typography.Text type="secondary" style={{ marginInlineStart: 8 }} dir="ltr">{p.updated_by}</Typography.Text>}
                    </Descriptions.Item>
                  </Descriptions>
                )}
              </Card>
            </Col>
          );
        })}
        <Col xs={24} lg={12}>
          <Card title={t('policies.mfa.title')}>
            <Typography.Paragraph>{t('policies.mfa.admins')}</Typography.Paragraph>
            <Typography.Paragraph>{t('policies.mfa.others')}</Typography.Paragraph>
            <Typography.Text type="secondary">{t('policies.mfa.fixed')}</Typography.Text>
          </Card>
        </Col>
      </Row>
    </>
  );
}
