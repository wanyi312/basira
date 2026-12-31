import type { Row } from '@basira/api';
import { useQuery } from '@tanstack/react-query';
import { Form, Input, InputNumber, Select, Space, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/** 采集区域（6.4）：以圆心和半径限定 ADS-B 等位置类信源的采集范围。 */
export default function Areas() {
  const { t } = useTranslation('admin');
  const sources = useQuery({ queryKey: ['src-sources'], queryFn: () => call.get<Row[]>('source', '/admin/sources') });
  const fields = (
    <>
      <Form.Item name="name" label={t('field.name')} rules={[{ required: true, max: 64 }]}><Input /></Form.Item>
      <Space>
        <Form.Item name="center_lat" label={t('field.center_lat')} rules={[{ required: true }]}><InputNumber min={-90} max={90} step={0.0001} dir="ltr" /></Form.Item>
        <Form.Item name="center_lng" label={t('field.center_lng')} rules={[{ required: true }]}><InputNumber min={-180} max={180} step={0.0001} dir="ltr" /></Form.Item>
        <Form.Item name="radius_km" label={t('field.radius_km')} rules={[{ required: true }]}><InputNumber min={1} max={500} /></Form.Item>
      </Space>
      <Form.Item name="source_ids" label={t('field.source_ids')}>
        <Select mode="multiple" options={(sources.data ?? []).map((s) => ({ value: String(s.id), label: String(s.name) }))} />
      </Form.Item>
      <Form.Item name="enabled" label={t('field.enabled')} valuePropName="checked"><Switch /></Form.Item>
    </>
  );
  return (
    <ConfigTable
      title={t('areas.title')}
      queryKey={['src-areas']}
      load={() => call.get<Row[]>('source', '/admin/collection-areas')}
      columns={['name', 'center_lat', 'center_lng', 'radius_km', 'source_ids', 'enabled']}
      create={{ fields, initialValues: { enabled: true, radius_km: 100 }, run: (v, key) => call.post('source', '/admin/collection-areas', v, key) }}
      actions={[
        {
          label: t('edit'),
          initialValues: (r) => ({ name: r.name, center_lat: r.center_lat, center_lng: r.center_lng, radius_km: r.radius_km, source_ids: r.source_ids, enabled: r.enabled }),
          fields: () => fields,
          run: (r, v, key) => call.put('source', `/admin/collection-areas/${r.id}`, v, key),
        },
      ]}
    />
  );
}
