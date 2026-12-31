import { PageHeader, DateTime } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Card, Select, Space, Table, Tag, Typography } from 'antd';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';
import { MapView } from '../components/MapView';
import { level, mapAreas, type GeoLayerDay, type GeoLayerResult } from '../gnss';

const LAYER = 'gnss_degradation';
const COLORS = { none: 'default', low: 'green', medium: 'orange', high: 'red' } as const;

/**
 * 导航精度降级（gpsjam 每日数据）：按日期查看各 H3 格子中报告导航精度降级的飞机比例。
 * 只是“降级比例”，不等于确有干扰（信源设计 3.3）；样本不足 20 架飞机的格子不计算比例。
 */
export default function Gnss() {
  const { t } = useTranslation('wb');
  const days = useQuery({ queryKey: ['geo-days', LAYER], queryFn: () => biz.get<GeoLayerDay[]>(`/geo-layers/${LAYER}/days`) });
  const [day, setDay] = useState<string>();
  const [minRatio, setMinRatio] = useState<number>(0.02);
  const current = day ?? days.data?.[0]?.day;
  const cells = useQuery({
    queryKey: ['geo-cells', LAYER, current, minRatio],
    enabled: !!current,
    queryFn: () => biz.get<GeoLayerResult>(`/geo-layers/${LAYER}`, { day: current, min_ratio: minRatio, limit: 5000 }),
  });
  const areas = useMemo(() => mapAreas(cells.data?.cells ?? []), [cells.data]);

  return (
    <>
      <PageHeader title={t('gnss.title')} sub={t('gnss.hint')} />
      <Alert type="info" showIcon style={{ marginBlockEnd: 12 }} message={t('gnss.caveat')} />
      <Space wrap style={{ marginBlockEnd: 12 }}>
        <Select
          style={{ width: 220 }}
          loading={days.isLoading}
          value={current}
          onChange={setDay}
          placeholder={t('gnss.day')}
          options={(days.data ?? []).map((d) => ({ value: d.day, label: t('gnss.dayOption', { day: d.day, flagged: d.flagged }) }))}
        />
        <Select
          style={{ width: 200 }}
          value={minRatio}
          onChange={setMinRatio}
          options={[0, 0.02, 0.1, 0.3].map((v) => ({ value: v, label: t('gnss.minRatio', { pct: Math.round(v * 100) }) }))}
        />
        {days.data?.[0] && (
          <Typography.Text type="secondary">
            {t('gnss.updated')} <DateTime value={days.data[0].updated_at} />
          </Typography.Text>
        )}
      </Space>
      {!days.isLoading && !days.data?.length && <Alert type="warning" showIcon message={t('gnss.noData')} />}
      {cells.data?.truncated && <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('gnss.truncated')} />}
      <Card size="small" style={{ marginBlockEnd: 12 }}>
        {cells.data && !cells.data.geometry ? (
          <Typography.Text type="secondary">{t('gnss.noGeometry')}</Typography.Text>
        ) : (
          <MapView areas={areas} height={420} />
        )}
      </Card>
      <Table
        size="small"
        rowKey="h3"
        loading={cells.isLoading}
        dataSource={cells.data?.cells ?? []}
        pagination={{ pageSize: 50 }}
        columns={[
          { title: t('gnss.cell'), dataIndex: 'h3', render: (v: string) => <span dir="ltr">{v}</span> },
          {
            title: t('gnss.center'),
            render: (_, c) => (c.lat != null && c.lng != null ? <span dir="ltr">{`${c.lat.toFixed(3)}, ${c.lng.toFixed(3)}`}</span> : '—'),
          },
          { title: t('gnss.good'), width: 100, render: (_, c) => c.metrics.good ?? '—' },
          { title: t('gnss.bad'), width: 100, render: (_, c) => c.metrics.bad ?? '—' },
          {
            title: t('gnss.ratio'),
            width: 140,
            render: (_, c) => {
              const r = c.metrics.degraded_ratio;
              const l = level(r);
              return <Tag color={COLORS[l]}>{r == null ? t('gnss.insufficient') : `${(r * 100).toFixed(1)}%`}</Tag>;
            },
          },
        ]}
      />
    </>
  );
}
