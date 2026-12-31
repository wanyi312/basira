import { type Entity } from '@basira/api';
import { Can } from '@basira/auth';
import { ActionButton } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Card, Descriptions, Form, Input, InputNumber, Space, Table, Tag, Typography } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';

/** 地名库记录（数据服务 /gazetteer）。 */
export interface Place {
  id: string;
  name: string;
  alt_names: string[];
  feature: string;
  country: string | null;
  lat: number;
  lng: number;
  population: number;
  codes: string[];
  precision_km: number;
}

export const fmtCoord = (lat: number, lng: number) =>
  `${Math.abs(lat).toFixed(4)}°${lat >= 0 ? 'N' : 'S'} ${Math.abs(lng).toFixed(4)}°${lng >= 0 ? 'E' : 'W'}`;

/** 地名库类别的大类：P 城镇、S 设施、H 水域、T 地形（岛屿）、A 行政区。 */
export const featureClass = (feature: string) => feature.split('.')[0];

/**
 * 地点坐标（doc/航迹参与交叉印证设计.md 3.1）：当前坐标、来源和精度；离线地名库的候选（同名多个时不自动采用，
 * 由人选）；查地名库；人工填写。可信层、公共实体不在这里改。
 */
export function GeoCard({ entity, onChanged }: { entity: Entity; onChanged: () => void }) {
  const { t } = useTranslation('wb');
  const [q, setQ] = useState('');
  const editable = entity.org_id !== 'PUBLIC' && entity.tier !== 'TRUSTED' && entity.state !== 'merged';
  const cand = useQuery({
    queryKey: ['entity', entity.id, 'geo-candidates'],
    queryFn: () => biz.get<{ candidates: Place[]; auto: string | null }>(`/graph/entities/${entity.id}/geo-candidates`),
  });
  const found = useQuery({
    queryKey: ['gazetteer', q],
    enabled: q.trim().length > 0,
    queryFn: () => biz.get<Place[]>('/gazetteer/search', { q, limit: 20 }),
  });
  const g = entity.geo;
  const save = (geo: Record<string, unknown>, reason: string, key: string) =>
    biz.post('/graph/changes', { reason, entities: [{ id: entity.id, expected_version: entity.version, geo }] }, key);
  const refresh = () => {
    void cand.refetch();
    onChanged();
  };
  const placeColumns = [
    {
      title: t('geo.place'),
      render: (_: unknown, p: Place) => (
        <Space direction="vertical" size={0}>
          <bdi>{p.name}</bdi>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t(`geo.feature.${featureClass(p.feature)}`)} {p.country ?? ''} {p.codes.map((c) => c.split(':')[1]).join(' ')}
          </Typography.Text>
        </Space>
      ),
    },
    { title: t('geo.coords'), render: (_: unknown, p: Place) => <bdi>{fmtCoord(p.lat, p.lng)}</bdi> },
    { title: t('geo.precision'), width: 90, render: (_: unknown, p: Place) => t('geo.km', { km: p.precision_km }) },
    {
      title: '',
      width: 90,
      render: (_: unknown, p: Place) =>
        editable && (
          <Can perm="biz.graph:edit" write>
            <ActionButton
              label={t('geo.use')}
              reason="required"
              button={{ size: 'small', type: 'link' }}
              disabledReason={g?.ref === p.id ? t('geo.current') : null}
              description={t('geo.useDesc', { name: p.name, coords: fmtCoord(p.lat, p.lng) })}
              onSubmit={(v, key) => save({ lat: p.lat, lng: p.lng, source: 'gazetteer', ref: p.id }, String(v.reason), key)}
              onDone={refresh}
            />
          </Can>
        ),
    },
  ];
  const candidates = cand.data?.candidates ?? [];

  return (
    <Card size="small" title={t('geo.title')} style={{ marginBlockStart: 12 }}>
      <Space direction="vertical" style={{ width: '100%' }}>
        <Descriptions size="small" column={1} bordered>
          <Descriptions.Item label={t('geo.coords')}>
            {g ? (
              <Space wrap>
                <bdi>{fmtCoord(g.lat, g.lng)}</bdi>
                {g.source && <Tag color={g.source === 'manual' ? 'blue' : g.source === 'text' ? 'purple' : 'default'}>{t(`geo.source.${g.source}`)}</Tag>}
                {g.precision_km != null && <Typography.Text type="secondary">{t('geo.within', { km: g.precision_km })}</Typography.Text>}
              </Space>
            ) : (
              <Typography.Text type="secondary">{t('geo.none')}</Typography.Text>
            )}
          </Descriptions.Item>
        </Descriptions>
        {editable && (
          <Can perm="biz.graph:edit" write>
            <ActionButton
              label={t('geo.manual')}
              reason="required"
              button={{ size: 'small' }}
              description={t('geo.manualDesc')}
              initialValues={g ? { lat: g.lat, lng: g.lng } : undefined}
              fields={() => (
                <Space>
                  <Form.Item name="lat" label={t('geo.lat')} rules={[{ required: true }, { type: 'number', min: -90, max: 90 }]}>
                    <InputNumber step={0.0001} style={{ width: 160 }} />
                  </Form.Item>
                  <Form.Item name="lng" label={t('geo.lng')} rules={[{ required: true }, { type: 'number', min: -180, max: 180 }]}>
                    <InputNumber step={0.0001} style={{ width: 160 }} />
                  </Form.Item>
                  <Form.Item name="precision_km" label={t('geo.precision')}>
                    <InputNumber min={0.01} max={1000} style={{ width: 120 }} />
                  </Form.Item>
                </Space>
              )}
              onSubmit={(v, key) =>
                save({ lat: v.lat, lng: v.lng, source: 'manual', precision_km: v.precision_km ?? undefined }, String(v.reason), key)
              }
              onDone={refresh}
            />
          </Can>
        )}
        <Typography.Text strong>{t('geo.candidates')}</Typography.Text>
        {candidates.length === 0 ? (
          <Typography.Text type="secondary">{t('geo.noCandidates')}</Typography.Text>
        ) : (
          <>
            {!g && !cand.data?.auto && candidates.length > 1 && <Typography.Text type="warning">{t('geo.ambiguous')}</Typography.Text>}
            <Table size="small" rowKey="id" pagination={false} dataSource={candidates} columns={placeColumns} />
          </>
        )}
        <Input.Search allowClear placeholder={t('geo.searchHint')} onSearch={(v) => setQ(v.trim())} style={{ maxWidth: 360 }} />
        {q && <Table size="small" rowKey="id" loading={found.isFetching} pagination={false} dataSource={found.data ?? []} columns={placeColumns} />}
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {t('geo.attribution')}{' '}
          <a href="https://www.geonames.org/" target="_blank" rel="noreferrer">GeoNames</a> (
          <a href="https://creativecommons.org/licenses/by/4.0/" target="_blank" rel="noreferrer">CC BY 4.0</a>),{' '}
          <a href="https://ourairports.com/data/" target="_blank" rel="noreferrer">OurAirports</a>
        </Typography.Text>
      </Space>
    </Card>
  );
}
