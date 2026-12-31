import type { LoginResult } from '@basira/api';
import { completeLogin, loginApi, useSession } from '@basira/auth';
import { Alert, Button, Card, Checkbox, Flex, Form, Input, Space, Typography } from 'antd';
import QRCode from 'qrcode';
import { useEffect, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Navigate, useLocation, useNavigate } from 'react-router';
import { errorText } from './errors';
import { LanguageSwitch } from './layout';

type Step =
  | { kind: 'password' }
  | { kind: 'mfa'; ticket: string }
  | { kind: 'enroll'; ticket: string; uri: string; secret: string; qr: string }
  | { kind: 'change'; ticket: string }
  | { kind: 'codes'; codes: string[]; next: LoginResult };

/**
 * 登录（3.1）：工号密码 → 动态口令（或首次绑定）→ 首次登录或过期时修改密码 → 完成。
 * 失败提示不区分“工号不存在”和“密码错误”（后端返回同一个错误码）。
 */
export function LoginPage({ title, subtitle }: { title: ReactNode; subtitle?: ReactNode }) {
  const { t } = useTranslation('auth');
  const status = useSession((s) => s.status);
  const endReason = useSession((s) => s.endReason);
  const nav = useNavigate();
  const loc = useLocation();
  const from = (loc.state as { from?: string } | null)?.from ?? '/';
  const [step, setStep] = useState<Step>({ kind: 'password' });
  const [error, setError] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const [saved, setSaved] = useState(false);

  useEffect(() => setError(null), [step.kind]);

  if (status === 'authenticated') return <Navigate to={from} replace />;

  const handle = async (r: LoginResult): Promise<void> => {
    if (r.recovery_codes && r.recovery_codes.length > 0 && step.kind !== 'codes') {
      setSaved(false);
      setStep({ kind: 'codes', codes: r.recovery_codes, next: { ...r, recovery_codes: null } });
      return;
    }
    switch (r.step) {
      case 'DONE':
        await completeLogin(r.tokens!);
        nav(from, { replace: true });
        return;
      case 'MFA_REQUIRED':
        setStep({ kind: 'mfa', ticket: r.ticket! });
        return;
      case 'MFA_ENROLL_REQUIRED': {
        const e = await loginApi.enroll(r.ticket!);
        const qr = await QRCode.toDataURL(e.otpauth_uri, { margin: 1, width: 180 });
        setStep({ kind: 'enroll', ticket: r.ticket!, uri: e.otpauth_uri, secret: e.secret, qr });
        return;
      }
      case 'PASSWORD_CHANGE_REQUIRED':
        setStep({ kind: 'change', ticket: r.ticket! });
        return;
    }
  };

  const run = async (fn: () => Promise<LoginResult>) => {
    setBusy(true);
    setError(null);
    try {
      await handle(await fn());
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  let body: ReactNode;
  switch (step.kind) {
    case 'password':
      body = (
        <Form layout="vertical" onFinish={(v: { employeeNo: string; password: string }) => run(() => loginApi.login(v.employeeNo.trim(), v.password))}>
          <Form.Item name="employeeNo" label={t('employeeNo')} rules={[{ required: true, message: t('required') }]}>
            <Input autoComplete="username" dir="ltr" autoFocus />
          </Form.Item>
          <Form.Item name="password" label={t('password')} rules={[{ required: true, message: t('required') }]}>
            <Input.Password autoComplete="current-password" dir="ltr" />
          </Form.Item>
          <Button type="primary" htmlType="submit" block loading={busy}>
            {t('login')}
          </Button>
        </Form>
      );
      break;
    case 'mfa':
      body = (
        <Form layout="vertical" onFinish={(v: { code: string }) => run(() => loginApi.verifyMfa(step.ticket, v.code.trim()))}>
          <Typography.Paragraph>{t('mfaPrompt')}</Typography.Paragraph>
          <Form.Item name="code" label={t('mfaCode')} rules={[{ required: true, message: t('required') }]} extra={t('recoveryHint')}>
            <Input autoComplete="one-time-code" dir="ltr" autoFocus inputMode="text" />
          </Form.Item>
          <Button type="primary" htmlType="submit" block loading={busy}>
            {t('verify')}
          </Button>
        </Form>
      );
      break;
    case 'enroll':
      body = (
        <Form layout="vertical" onFinish={(v: { code: string }) => run(() => loginApi.confirmEnroll(step.ticket, v.code.trim()))}>
          <Typography.Paragraph>{t('enrollPrompt')}</Typography.Paragraph>
          <Flex vertical align="center" gap={8} style={{ marginBlockEnd: 12 }}>
            <img src={step.qr} alt={t('qrAlt')} width={180} height={180} />
            <Typography.Text type="secondary">{t('manualKey')}</Typography.Text>
            <Typography.Text code copyable dir="ltr">
              {step.secret}
            </Typography.Text>
          </Flex>
          <Form.Item name="code" label={t('mfaCode')} rules={[{ required: true, message: t('required') }]}>
            <Input autoComplete="one-time-code" dir="ltr" inputMode="numeric" />
          </Form.Item>
          <Button type="primary" htmlType="submit" block loading={busy}>
            {t('bind')}
          </Button>
        </Form>
      );
      break;
    case 'codes':
      body = (
        <Space direction="vertical" style={{ width: '100%' }}>
          <Alert type="warning" showIcon message={t('codesTitle')} description={t('codesBody')} />
          <pre dir="ltr" style={{ background: 'var(--basira-code-bg)', padding: 12, columns: 2 }}>
            {step.codes.join('\n')}
          </pre>
          <Checkbox checked={saved} onChange={(e) => setSaved(e.target.checked)}>
            {t('codesSaved')}
          </Checkbox>
          <Button type="primary" block disabled={!saved} loading={busy} onClick={() => run(async () => step.next)}>
            {t('continue')}
          </Button>
        </Space>
      );
      break;
    case 'change':
      body = (
        <Form layout="vertical" onFinish={(v: { pw: string }) => run(() => loginApi.changePasswordByTicket(step.ticket, v.pw))}>
          <Typography.Paragraph>{t('changePrompt')}</Typography.Paragraph>
          <Form.Item name="pw" label={t('newPassword')} rules={[{ required: true, message: t('required') }]}>
            <Input.Password autoComplete="new-password" dir="ltr" />
          </Form.Item>
          <Form.Item
            name="pw2"
            label={t('confirmPassword')}
            dependencies={['pw']}
            rules={[
              { required: true, message: t('required') },
              ({ getFieldValue }) => ({
                validator: async (_, v) => {
                  if (v && v !== getFieldValue('pw')) throw new Error(t('mismatch'));
                },
              }),
            ]}
          >
            <Input.Password autoComplete="new-password" dir="ltr" />
          </Form.Item>
          <Button type="primary" htmlType="submit" block loading={busy}>
            {t('changeAndLogin')}
          </Button>
        </Form>
      );
      break;
  }

  return (
    <Flex justify="center" align="center" style={{ minHeight: '100vh', background: 'var(--basira-page-bg)' }}>
      <Card style={{ width: 400 }}>
        <Flex justify="space-between" align="center" style={{ marginBlockEnd: 16 }}>
          <div>
            <Typography.Title level={4} style={{ margin: 0 }}>
              {title}
            </Typography.Title>
            {subtitle && <Typography.Text type="secondary">{subtitle}</Typography.Text>}
          </div>
          <LanguageSwitch />
        </Flex>
        {endReason && step.kind === 'password' && !error && (
          <Alert style={{ marginBlockEnd: 12 }} type="info" showIcon message={t(`ended.${endReason}`, { defaultValue: t('ended.default') })} />
        )}
        {error != null && <Alert style={{ marginBlockEnd: 12 }} type="error" showIcon message={errorText(error)} />}
        {body}
        {step.kind !== 'password' && (
          <Button type="link" block onClick={() => setStep({ kind: 'password' })}>
            {t('restart')}
          </Button>
        )}
      </Card>
    </Flex>
  );
}
