import { Form, Input, Modal } from 'antd';
import type { TFunction } from 'i18next';
import { call } from '../api';
import type { RowAction } from './ConfigTable';

/** 联系方式表单项（手机号、邮箱；留空表示清除）。 */
export function ContactFields({ t }: { t: TFunction }) {
  return (
    <>
      <Form.Item name="phone" label={t('admin:field.phone')} rules={[{ pattern: /^\+?[\d\s-]{5,24}$/, message: t('admin:contact.badPhone') }]}>
        <Input dir="ltr" placeholder="+86 138 0000 8000" />
      </Form.Item>
      <Form.Item name="email" label={t('admin:field.email')} rules={[{ type: 'email', message: t('admin:contact.badEmail') }]}>
        <Input dir="ltr" />
      </Form.Item>
    </>
  );
}

/**
 * 账号联系方式的行操作：查看（明文，记审计）和修改。{@code base} 为 {@code /accounts}（平台）或 {@code /org/accounts}（本组织）。
 */
export function contactActions(t: TFunction, base: string, canWrite: boolean): RowAction[] {
  const out: RowAction[] = [
    {
      label: t('admin:contact.view'),
      direct: true,
      write: false,
      run: (r) => call.get<Record<string, unknown>>('iam', `${base}/${r.id}/contact`),
      onDone: (res) => {
        const c = (res ?? {}) as Record<string, unknown>;
        Modal.info({
          title: t('admin:contact.title'),
          content: (
            <div dir="ltr">
              <div>{t('admin:field.phone')}: {String(c.phone ?? '—')}</div>
              <div>{t('admin:field.email')}: {String(c.email ?? '—')}</div>
            </div>
          ),
        });
      },
    },
  ];
  if (canWrite)
    out.push({
      label: t('admin:contact.edit'),
      reason: 'none',
      description: () => t('admin:contact.editHint'),
      fields: () => <ContactFields t={t} />,
      run: (r, v, key) => call.put('iam', `${base}/${r.id}/contact`, { phone: v.phone || null, email: v.email || null }, key),
    });
  return out;
}
