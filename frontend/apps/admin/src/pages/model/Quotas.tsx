import type { Row } from '@basira/api';
import { useQuery } from '@tanstack/react-query';
import { Form, InputNumber, Select } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/** 组织配额（6.4）：每个组织、每种能力的每日用量上限和并发上限。 */
export default function Quotas() {
  const { t } = useTranslation('admin');
  const orgs = useQuery({ queryKey: ['iam-orgs'], queryFn: () => call.get<Row[]>('iam', '/orgs') });
  const [org, setOrg] = useState<string | undefined>();
  const limits = (
    <>
      <Form.Item name="daily_limit" label={t('field.daily_limit')}><InputNumber min={0} style={{ width: 200 }} /></Form.Item>
      <Form.Item name="max_concurrency" label={t('field.max_concurrency')}><InputNumber min={1} style={{ width: 200 }} /></Form.Item>
    </>
  );
  return (
    <ConfigTable
      title={t('quotas.title')}
      queryKey={['me-quotas', org]}
      rowKey="capability"
      load={() => (org ? call.get<Row[]>('model', '/admin/quotas', { org_id: org }) : Promise.resolve([]))}
      columns={['capability', 'daily_limit', 'max_concurrency', 'updated_at']}
      extra={<Select placeholder={t('field.org_id')} style={{ width: 220 }} value={org} onChange={setOrg} options={(orgs.data ?? []).map((o) => ({ value: String(o.id), label: String(o.name) }))} />}
      create={
        org
          ? {
              label: t('quotas.set'),
              fields: (
                <>
                  <Form.Item name="capability" label={t('field.capability')} rules={[{ required: true }]}>
                    <Select options={['asr', 'diarize', 'voiceprint.extract', 'ocr', 'translate', 'extract.entity', 'extract.relation', 'embed', 'summarize'].map((c) => ({ value: c, label: c }))} />
                  </Form.Item>
                  {limits}
                </>
              ),
              run: (v, key) => call.put('model', `/admin/quotas/${org}/${v.capability}`, { daily_limit: v.daily_limit ?? null, max_concurrency: v.max_concurrency ?? null }, key),
            }
          : undefined
      }
      actions={[
        {
          label: t('edit'),
          initialValues: (r) => ({ daily_limit: r.daily_limit, max_concurrency: r.max_concurrency }),
          fields: () => limits,
          run: (r, v, key) => call.put('model', `/admin/quotas/${org}/${r.capability}`, { daily_limit: v.daily_limit ?? null, max_concurrency: v.max_concurrency ?? null }, key),
        },
      ]}
    />
  );
}
