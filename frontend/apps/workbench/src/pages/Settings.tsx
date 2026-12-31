import { api, type Row } from '@basira/api';
import { loginApi } from '@basira/auth';
import { LANGUAGES, setLanguage, useLanguage, usePrefs, type Language } from '@basira/i18n';
import { DateTime, PageHeader, useErrorMessage } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { App, Button, Card, Checkbox, Col, Form, Input, Radio, Row as AntRow, Select, Space, Table, TimePicker } from 'antd';
import dayjs from 'dayjs';
import { useEffect } from 'react';
import { useTranslation } from 'react-i18next';
import { MyContact, MyMfa } from '../components/MyAccount';

const ZONES: string[] = (Intl as unknown as { supportedValuesOf?: (k: string) => string[] }).supportedValuesOf?.('timeZone') ?? ['UTC'];

function Display() {
  const { t } = useTranslation('wb');
  const { lang } = useLanguage();
  const p = usePrefs();
  return (
    <Card size="small" title={t('settings.display')}>
      <Form layout="vertical">
        <Form.Item label={t('settings.language')}>
          <Radio.Group value={lang} onChange={(e) => void setLanguage(e.target.value as Language)} options={LANGUAGES.map((l) => ({ value: l.code, label: l.label }))} />
        </Form.Item>
        <Form.Item label={t('settings.timeZone')} extra={t('settings.timeZoneHint')}>
          <Select showSearch allowClear value={p.timeZone ?? undefined} placeholder={Intl.DateTimeFormat().resolvedOptions().timeZone} onChange={(v) => p.set({ timeZone: v ?? null })} options={ZONES.map((z) => ({ value: z, label: z }))} />
        </Form.Item>
        <Form.Item label={t('settings.numerals')} extra={t('settings.numeralsHint')}>
          <Radio.Group value={p.numerals} onChange={(e) => p.set({ numerals: e.target.value })} options={[{ value: 'latn', label: '0123' }, { value: 'arab', label: '٠١٢٣' }]} />
        </Form.Item>
        <Form.Item label={t('settings.coords')}>
          <Radio.Group value={p.coords} onChange={(e) => p.set({ coords: e.target.value })} options={[{ value: 'decimal', label: '24.12345, 54.12345' }, { value: 'dms', label: '24°07′24.4″N' }]} />
        </Form.Item>
      </Form>
    </Card>
  );
}

function Notifications() {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const err = useErrorMessage();
  const [form] = Form.useForm();
  const q = useQuery({ queryKey: ['ntf-prefs'], queryFn: () => api.get<Row>('/api/ntf/me/preferences') });
  useEffect(() => {
    if (!q.data) return;
    const qh = q.data.quiet_hours as Row | null;
    form.setFieldsValue({
      locale: q.data.locale,
      muted: q.data.muted,
      quiet: qh ? [dayjs(`2000-01-01T${String(qh.start)}`), dayjs(`2000-01-01T${String(qh.end)}`)] : null,
      zone: qh?.zone ?? Intl.DateTimeFormat().resolvedOptions().timeZone,
    });
  }, [q.data, form]);
  const save = async (v: { locale: string; muted: string[]; quiet?: [dayjs.Dayjs, dayjs.Dayjs] | null; zone?: string }) => {
    try {
      await api.put('/api/ntf/me/preferences', {
        locale: v.locale,
        muted: v.muted ?? [],
        quiet_hours: v.quiet ? { start: v.quiet[0].format('HH:mm'), end: v.quiet[1].format('HH:mm'), zone: v.zone } : null,
      });
      void message.success(t('common:saved'));
    } catch (e) {
      err(e);
    }
  };
  return (
    <Card size="small" title={t('settings.notifications')} loading={q.isLoading}>
      <Form form={form} layout="vertical" onFinish={save}>
        <Form.Item name="locale" label={t('settings.messageLanguage')}>
          <Select options={[{ value: 'zh', label: '中文' }, { value: 'en', label: 'English' }, { value: 'ar', label: 'العربية' }]} />
        </Form.Item>
        <Form.Item name="muted" label={t('settings.muted')}>
          <Checkbox.Group options={((q.data?.closable_categories as string[]) ?? []).map((c) => ({ value: c, label: t(`messages.cat.${c}`, { defaultValue: c }) }))} />
        </Form.Item>
        <Space>
          <Form.Item name="quiet" label={t('settings.quietHours')}>
            <TimePicker.RangePicker format="HH:mm" order={false} />
          </Form.Item>
          <Form.Item name="zone" label={t('settings.timeZone')}>
            <Select showSearch style={{ width: 200 }} options={ZONES.map((z) => ({ value: z, label: z }))} />
          </Form.Item>
        </Space>
        <Button htmlType="submit" type="primary">{t('common:action.save')}</Button>
      </Form>
    </Card>
  );
}

function Password() {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const err = useErrorMessage();
  const [form] = Form.useForm();
  return (
    <Card size="small" title={t('settings.password')}>
      <Form
        form={form}
        layout="vertical"
        onFinish={async (v: { old: string; pw: string }) => {
          try {
            await loginApi.changePassword(v.old, v.pw);
            form.resetFields();
            void message.success(t('settings.passwordChanged'));
          } catch (e) {
            err(e);
          }
        }}
      >
        <Form.Item name="old" label={t('settings.oldPassword')} rules={[{ required: true }]}>
          <Input.Password autoComplete="current-password" dir="ltr" />
        </Form.Item>
        <Form.Item name="pw" label={t('auth:newPassword')} rules={[{ required: true }]}>
          <Input.Password autoComplete="new-password" dir="ltr" />
        </Form.Item>
        <Form.Item
          name="pw2"
          label={t('auth:confirmPassword')}
          dependencies={['pw']}
          rules={[{ required: true }, ({ getFieldValue }) => ({ validator: async (_, v) => { if (v && v !== getFieldValue('pw')) throw new Error(t('auth:mismatch')); } })]}
        >
          <Input.Password autoComplete="new-password" dir="ltr" />
        </Form.Item>
        <Button htmlType="submit">{t('settings.changePassword')}</Button>
      </Form>
    </Card>
  );
}

function Sessions() {
  const { t } = useTranslation('wb');
  const q = useQuery({ queryKey: ['my-sessions'], queryFn: () => api.get<Row[]>('/api/iam/me/sessions') });
  return (
    <Card size="small" title={t('settings.sessions')}>
      <Table<Row>
        size="small"
        rowKey={(r) => String(r.id)}
        pagination={false}
        dataSource={q.data ?? []}
        columns={[
          { title: 'IP', render: (_, r) => <bdi>{String(r.client_ip ?? '')}</bdi> },
          { title: t('settings.userAgent'), render: (_, r) => <bdi style={{ fontSize: 12 }}>{String(r.user_agent ?? '').slice(0, 80)}</bdi> },
          { title: t('settings.lastActive'), render: (_, r) => <DateTime value={r.last_active_at as string} /> },
          { title: t('received.expires'), render: (_, r) => <DateTime value={r.expires_at as string} /> },
        ]}
      />
    </Card>
  );
}

/** 个人设置（6.1）：界面语言、时区、数字格式；通知偏好；修改密码；我的登录会话。 */
export default function Settings() {
  const { t } = useTranslation('wb');
  return (
    <>
      <PageHeader title={t('settings.title')} />
      <AntRow gutter={[16, 16]}>
        <Col xs={24} lg={12}><Display /></Col>
        <Col xs={24} lg={12}><Notifications /></Col>
        <Col xs={24} lg={12}><Password /></Col>
        <Col xs={24} lg={12}><Sessions /></Col>
        <Col xs={24} lg={12}><MyMfa /></Col>
        <Col xs={24} lg={12}><MyContact /></Col>
      </AntRow>
    </>
  );
}
