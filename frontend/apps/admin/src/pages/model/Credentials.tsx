import type { Row } from '@basira/api';
import { Alert, Form, Input, Tag } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

const NAME = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;

/** source 列表头用 field.origin（field.source 是“信源”）。 */
const load = async (): Promise<Row[]> => (await call.get<Row[]>('model', '/admin/credentials')).map((r) => ({ ...r, origin: r.source }));

/**
 * 模型凭据（API Key）：加密保存，只能写入、替换（轮换）、删除，不能读出，列表只显示指纹。
 * 提供方通过 credential_ref 引用；挂载的密钥文件（MOUNTED）也列出来，但只能在服务器上更换。
 */
export default function Credentials() {
  const { t } = useTranslation('admin');
  const list = useQuery({ queryKey: ['me-credentials'], queryFn: load });
  const writable = (list.data ?? []).every((r) => r.writable !== false);
  const secret = (
    <Form.Item name="secret" label={t('credentials.secret')} extra={t('credentials.secretHint')}
      rules={[{ required: true, whitespace: true }, { max: 4096 }]}>
      <Input.Password autoComplete="new-password" visibilityToggle={false} />
    </Form.Item>
  );
  return (
    <>
      {list.data && list.data.length > 0 && !writable && (
        <Alert type="warning" showIcon message={t('credentials.noKey')} style={{ marginBlockEnd: 12 }} />
      )}
      <ConfigTable
        title={t('credentials.title')}
        sub={t('credentials.sub')}
        queryKey={['me-credentials']}
        rowKey="name"
        detail={false}
        load={load}
        columns={[
          'name',
          { key: 'origin', render: (v) => <Tag>{t(`credentials.source.${String(v)}`, { defaultValue: String(v) })}</Tag> },
          { key: 'fingerprint', render: (v) => (v ? <code>{String(v)}</code> : '—') },
          { key: 'used_by', render: (v) => (Array.isArray(v) && v.length ? v.join(', ') : '—') },
          'updated_at',
          'updated_by',
        ]}
        create={{
          label: t('credentials.add'),
          fields: (
            <>
              <Form.Item name="name" label={t('credentials.name')} extra={t('credentials.nameHint')}
                rules={[{ required: true }, { pattern: NAME, message: t('credentials.nameHint') }]}>
                <Input autoComplete="off" />
              </Form.Item>
              {secret}
            </>
          ),
          run: (v, key) => call.put('model', `/admin/credentials/${encodeURIComponent(String(v.name))}`, { secret: v.secret }, key),
        }}
        actions={[
          {
            label: t('credentials.rotate'),
            show: (r) => r.writable !== false,
            description: (r) => t('credentials.rotateImpact', { name: String(r.name) }),
            fields: () => secret,
            run: (r, v, key) => call.put('model', `/admin/credentials/${encodeURIComponent(String(r.name))}`, { secret: v.secret }, key),
          },
          {
            label: t('credentials.delete'),
            danger: true,
            show: (r) => r.origin === 'CONSOLE',
            description: (r) => t('credentials.deleteImpact', { name: String(r.name) }),
            run: (r, _v, key) => call.del('model', `/admin/credentials/${encodeURIComponent(String(r.name))}`, key),
          },
        ]}
      />
    </>
  );
}
