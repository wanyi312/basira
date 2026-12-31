import type { Row } from '@basira/api';
import { Form, Input } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/** 消息模板（6.4 系统管理员）：每个类别三种语言各一份；占位符写成 {name}。 */
export default function Templates() {
  const { t } = useTranslation('admin');
  return (
    <ConfigTable
      title={t('ntfTemplates.title')}
      sub={t('ntfTemplates.sub')}
      queryKey={['ntf-templates']}
      rowKey="_k"
      load={async () => (await call.get<Row[]>('ntf', '/admin/templates')).map((r) => ({ ...r, _k: `${r.category}/${r.locale}` }))}
      columns={['category', 'locale', 'title', 'summary', 'version', 'updated_at']}
      actions={[
        {
          label: t('edit'),
          initialValues: (r) => ({ title: r.title, summary: r.summary }),
          fields: (r) => (
            <>
              <Form.Item name="title" label={t('field.title')} rules={[{ required: true, max: 200 }]}>
                <Input dir={r.locale === 'ar' ? 'rtl' : 'auto'} />
              </Form.Item>
              <Form.Item name="summary" label={t('field.summary')} rules={[{ required: true, max: 1000 }]}>
                <Input.TextArea rows={4} dir={r.locale === 'ar' ? 'rtl' : 'auto'} />
              </Form.Item>
            </>
          ),
          run: (r, v, key) => call.put('ntf', '/admin/templates', { category: r.category, locale: r.locale, title: v.title, summary: v.summary }, key),
        },
      ]}
    />
  );
}
