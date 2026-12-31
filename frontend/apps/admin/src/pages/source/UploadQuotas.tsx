import type { Row } from '@basira/api';
import { formatBytes } from '@basira/i18n';
import { ClassificationTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Form, InputNumber, Select, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

interface Quotas {
  classification_levels: string[];
  default: { daily_bytes: number; max_classification: string };
  orgs: Row[];
}

const MB = 1024 * 1024;

/** 上传配额（6.4）：每个组织每日可上传的总量和最高密级；未单独设置的组织使用默认值。 */
export default function UploadQuotas() {
  const { t } = useTranslation('admin');
  const orgs = useQuery({ queryKey: ['iam-orgs'], queryFn: () => call.get<Row[]>('iam', '/orgs') });
  const meta = useQuery({ queryKey: ['src-upload-quotas'], queryFn: () => call.get<Quotas>('source', '/admin/upload-quotas') });
  const levels = meta.data?.classification_levels ?? [];
  const fields = (withOrg: boolean) => (
    <>
      {withOrg && (
        <Form.Item name="org_id" label={t('field.org_id')} rules={[{ required: true }]}>
          <Select options={(orgs.data ?? []).map((o) => ({ value: String(o.id), label: String(o.name) }))} />
        </Form.Item>
      )}
      <Form.Item name="daily_mb" label={t('field.daily_mb')} rules={[{ required: true }]}><InputNumber min={0} /></Form.Item>
      <Form.Item name="max_classification" label={t('field.max_classification')} rules={[{ required: true }]}>
        <Select options={levels.map((l) => ({ value: l, label: t(`common:classification.${l}`, { defaultValue: l }) }))} />
      </Form.Item>
    </>
  );
  const body = (org: unknown, v: Record<string, unknown>) => ({ org_id: org, daily_bytes: Math.round(Number(v.daily_mb) * MB), max_classification: v.max_classification });
  return (
    <ConfigTable
      title={t('uploadQuotas.title')}
      sub={
        meta.data && (
          <Typography.Text type="secondary">
            {t('uploadQuotas.default', { size: formatBytes(meta.data.default.daily_bytes) })} <ClassificationTag value={meta.data.default.max_classification} />
          </Typography.Text>
        )
      }
      queryKey={['src-upload-quotas', 'rows']}
      rowKey="org_id"
      load={async () => (await call.get<Quotas>('source', '/admin/upload-quotas')).orgs}
      columns={['org_id', { key: 'daily_bytes', render: (v) => formatBytes(Number(v)) }, { key: 'max_classification', render: (v) => <ClassificationTag value={String(v)} /> }, 'updated_at']}
      create={{ label: t('uploadQuotas.set'), fields: fields(true), run: (v, key) => call.put('source', '/admin/upload-quotas', body(v.org_id, v), key) }}
      actions={[
        {
          label: t('edit'),
          initialValues: (r) => ({ daily_mb: Math.round(Number(r.daily_bytes) / MB), max_classification: r.max_classification }),
          fields: () => fields(false),
          run: (r, v, key) => call.put('source', '/admin/upload-quotas', body(r.org_id, v), key),
        },
      ]}
    />
  );
}
