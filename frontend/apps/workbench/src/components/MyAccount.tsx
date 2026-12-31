import { api, type Enrollment, type Row } from '@basira/api';
import { DateTime, useErrorMessage } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, App, Button, Card, Descriptions, Form, Input, Modal, Space, Typography } from 'antd';
import QRCode from 'qrcode';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';

interface MfaStatus {
  required: boolean;
  bound: boolean;
  bound_at?: string | null;
  recovery_codes_left?: number;
  pending?: boolean;
}

/** 显示一次性恢复码。 */
function showCodes(modal: ReturnType<typeof App.useApp>['modal'], t: (k: string, o?: Record<string, unknown>) => string, codes: string[], revoked?: number) {
  modal.info({
    title: t('account.recoveryCodes'),
    width: 520,
    content: (
      <>
        <Typography.Paragraph>{t('account.recoveryCodesBody')}</Typography.Paragraph>
        <Typography.Paragraph copyable={{ text: codes.join('\n') }}>
          <pre dir="ltr" style={{ margin: 0 }}>{codes.join('\n')}</pre>
        </Typography.Paragraph>
        {revoked != null && revoked > 0 && <Alert type="info" showIcon message={t('account.sessionsRevoked', { n: revoked })} />}
      </>
    ),
  });
}

/** 双因素认证（本人）：绑定或更换验证器、重新生成恢复码、解除绑定（必须启用双因素的账号不能解除）。 */
export function MyMfa() {
  const { t } = useTranslation('wb');
  const { modal, message } = App.useApp();
  const err = useErrorMessage();
  const q = useQuery({ queryKey: ['me-mfa'], queryFn: () => api.get<MfaStatus>('/api/iam/me/mfa') });
  const [confirm, setConfirm] = useState<null | 'enroll' | 'codes' | 'unbind'>(null);
  const [enroll, setEnroll] = useState<(Enrollment & { qr: string }) | null>(null);
  const [form] = Form.useForm();
  const [codeForm] = Form.useForm();
  const s = q.data;

  const submitIdentity = async (v: { password: string; code?: string }) => {
    try {
      if (confirm === 'enroll') {
        const e = await api.post<Enrollment>('/api/iam/me/mfa', { password: v.password, code: v.code || null });
        setEnroll({ ...e, qr: await QRCode.toDataURL(e.otpauth_uri, { margin: 1, width: 180 }) });
      } else if (confirm === 'codes') {
        const r = await api.post<{ recovery_codes: string[] }>('/api/iam/me/mfa/recovery-codes', { password: v.password, code: v.code || null });
        showCodes(modal, t, r.recovery_codes);
      } else if (confirm === 'unbind') {
        await api.del('/api/iam/me/mfa', { body: { password: v.password, code: v.code || null } });
        void message.success(t('account.unbound'));
      }
      setConfirm(null);
      form.resetFields();
      void q.refetch();
    } catch (e) {
      err(e);
    }
  };

  const confirmEnroll = async (v: { code: string }) => {
    try {
      const r = await api.post<{ recovery_codes: string[]; sessions_revoked: number }>('/api/iam/me/mfa/confirm', { code: v.code });
      setEnroll(null);
      codeForm.resetFields();
      showCodes(modal, t, r.recovery_codes, r.sessions_revoked);
      void q.refetch();
    } catch (e) {
      err(e);
    }
  };

  return (
    <Card size="small" title={t('account.mfa')} loading={q.isLoading}>
      {s && (
        <>
          <Descriptions size="small" column={1}>
            <Descriptions.Item label={t('account.mfaStatus')}>{s.bound ? t('account.bound') : t('account.notBound')}</Descriptions.Item>
            {s.bound_at && <Descriptions.Item label={t('account.boundAt')}><DateTime value={s.bound_at} /></Descriptions.Item>}
            {s.bound && <Descriptions.Item label={t('account.codesLeft')}>{s.recovery_codes_left ?? 0}</Descriptions.Item>}
          </Descriptions>
          {s.bound && (s.recovery_codes_left ?? 0) <= 2 && <Alert type="warning" showIcon message={t('account.codesLow')} style={{ marginBottom: 12 }} />}
          <Space wrap>
            <Button type={s.bound ? 'default' : 'primary'} onClick={() => setConfirm('enroll')}>{s.bound ? t('account.rebind') : t('account.bind')}</Button>
            {s.bound && <Button onClick={() => setConfirm('codes')}>{t('account.newCodes')}</Button>}
            {s.bound && !s.required && <Button danger onClick={() => setConfirm('unbind')}>{t('account.unbind')}</Button>}
          </Space>
          {s.required && <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>{t('account.required')}</Typography.Paragraph>}
        </>
      )}
      <Modal open={confirm != null} title={t('account.confirmIdentity')} onCancel={() => setConfirm(null)} onOk={() => form.submit()} destroyOnHidden>
        <Form form={form} layout="vertical" onFinish={submitIdentity}>
          <Form.Item name="password" label={t('settings.oldPassword')} rules={[{ required: true }]}>
            <Input.Password autoComplete="current-password" />
          </Form.Item>
          {s?.bound && (
            <Form.Item name="code" label={t('account.codeOrRecovery')} rules={[{ required: true }]}>
              <Input dir="ltr" autoComplete="one-time-code" />
            </Form.Item>
          )}
        </Form>
      </Modal>
      <Modal open={enroll != null} title={t('account.scan')} onCancel={() => setEnroll(null)} onOk={() => codeForm.submit()} destroyOnHidden>
        {enroll && (
          <>
            <Space direction="vertical" align="center" style={{ width: '100%' }}>
              <img src={enroll.qr} alt="" width={180} height={180} />
              <Typography.Text code copyable dir="ltr">{enroll.secret}</Typography.Text>
            </Space>
            <Alert type="info" showIcon message={t('account.rebindHint')} style={{ margin: '12px 0' }} />
            <Form form={codeForm} layout="vertical" onFinish={confirmEnroll}>
              <Form.Item name="code" label={t('account.firstCode')} rules={[{ required: true, pattern: /^\d{6}$/ }]}>
                <Input dir="ltr" maxLength={6} autoComplete="one-time-code" />
              </Form.Item>
            </Form>
          </>
        )}
      </Modal>
    </Card>
  );
}

/** 本人联系方式（用于找回密码和告警通知；加密保存）。 */
export function MyContact() {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const err = useErrorMessage();
  const [form] = Form.useForm();
  const q = useQuery({ queryKey: ['me-contact'], queryFn: () => api.get<Row>('/api/iam/me/contact') });
  useEffect(() => {
    if (q.data) form.setFieldsValue({ phone: q.data.phone ?? '', email: q.data.email ?? '' });
  }, [q.data, form]);
  return (
    <Card size="small" title={t('account.contact')} loading={q.isLoading}>
      <Form
        form={form}
        layout="vertical"
        onFinish={async (v: { phone?: string; email?: string }) => {
          try {
            await api.put('/api/iam/me/contact', { phone: v.phone || null, email: v.email || null });
            void message.success(t('common:saved'));
            void q.refetch();
          } catch (e) {
            err(e);
          }
        }}
      >
        <Form.Item name="phone" label={t('account.phone')} rules={[{ pattern: /^\+?[\d\s-]{5,24}$/, message: t('account.badPhone') }]}>
          <Input dir="ltr" />
        </Form.Item>
        <Form.Item name="email" label={t('account.email')} rules={[{ type: 'email', message: t('account.badEmail') }]}>
          <Input dir="ltr" />
        </Form.Item>
        <Button type="primary" htmlType="submit">{t('common:action.save')}</Button>
      </Form>
    </Card>
  );
}
