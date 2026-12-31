import { MinusCircleOutlined, PlusOutlined } from '@ant-design/icons';

import { ActionButton, DateTime, PageHeader, StatusTag, useErrorMessage } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Button, Card, Col, Drawer, Form, Input, InputNumber, Row as AntRow, Select, Space, Table, Tag } from 'antd';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';
import { AreaPicker } from '../components/AreaPicker';
import { MapView, type Area } from '../components/MapView';

const KINDS = ['ENTITY', 'IDENTIFIER', 'KEYWORD', 'AREA'] as const;

interface Item {
  kind: (typeof KINDS)[number];
  value?: string;
  area?: Area;
}

interface UiItem {
  kind: Item['kind'];
  value?: string;
  /** AREA：多边形 "lng,lat; lng,lat; ..." 或圆心 "lat,lng" + 半径 */
  shape?: 'polygon' | 'circle';
  coords?: string;
  radius_km?: number;
}

interface Watchlist {
  id: string;
  name: string;
  status: string;
  version: number;
  updated_at: string;
  items: Item[];
}

export function itemToUi(i: Item): UiItem {
  if (i.kind !== 'AREA' || !i.area) return { kind: i.kind, value: i.value };
  if (i.area.polygon) return { kind: 'AREA', shape: 'polygon', coords: i.area.polygon.map((p) => `${p[0]}, ${p[1]}`).join('; ') };
  return { kind: 'AREA', shape: 'circle', coords: `${i.area.center?.lat}, ${i.area.center?.lng}`, radius_km: i.area.radius_km };
}

export function uiToItem(u: UiItem): Item {
  if (u.kind !== 'AREA') return { kind: u.kind, value: (u.value ?? '').trim() };
  const nums = (s: string) => s.split(/[,\s]+/).filter(Boolean).map(Number);
  if (u.shape === 'circle') {
    const [lat, lng] = nums(u.coords ?? '');
    return { kind: 'AREA', area: { center: { lat, lng }, radius_km: u.radius_km } };
  }
  const polygon = (u.coords ?? '').split(';').map((p) => nums(p)).filter((p) => p.length === 2);
  return { kind: 'AREA', area: { polygon } };
}

/** 关注范围（6.1）：关注实体、识别码（类型:值）、关键词、地理区域。区域暂以坐标输入，地图上预览。 */
export default function Watchlists() {
  const { t } = useTranslation('wb');
  const err = useErrorMessage();
  const q = useQuery({ queryKey: ['watchlists'], queryFn: () => biz.get<Watchlist[]>('/watchlists') });
  const [editing, setEditing] = useState<Watchlist | null | undefined>(undefined);
  const [form] = Form.useForm<{ name: string; items: UiItem[] }>();
  const [busy, setBusy] = useState(false);
  // 区域条目：在地图上画（打开时的条目序号和已有区域）
  const [drawing, setDrawing] = useState<{ index: number; initial: Area | null } | null>(null);
  const startDrawing = (index: number) => {
    const u = (form.getFieldValue(['items', index]) ?? {}) as UiItem;
    let initial: Area | null = null;
    try {
      initial = u.coords ? (uiToItem({ ...u, kind: 'AREA' }).area ?? null) : null;
    } catch {
      initial = null;
    }
    setDrawing({ index, initial });
  };
  const setArea = (index: number, a: Area) => {
    const list = [...((form.getFieldValue('items') as UiItem[]) ?? [])];
    list[index] = itemToUi({ kind: 'AREA', area: a });
    form.setFieldsValue({ items: list });
  };
  const watched = Form.useWatch('items', form);
  const preview = useMemo<Area[]>(() => {
    try {
      return (watched ?? []).filter((i) => i?.kind === 'AREA' && i.coords).map((i) => uiToItem(i).area!).filter(Boolean);
    } catch {
      return [];
    }
  }, [watched]);

  const open = (w: Watchlist | null) => {
    setEditing(w);
    form.setFieldsValue(w ? { name: w.name, items: w.items.map(itemToUi) } : { name: '', items: [{ kind: 'KEYWORD' }] });
  };

  const save = async (v: { name: string; items: UiItem[] }) => {
    setBusy(true);
    try {
      const body = { name: v.name, items: (v.items ?? []).map(uiToItem) };
      if (editing) await biz.put(`/watchlists/${editing.id}`, { ...body, expected_version: editing.version });
      else await biz.post('/watchlists', body);
      setEditing(undefined);
      void q.refetch();
    } catch (e) {
      err(e);
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <PageHeader
        title={t('watch.title')}
        extra={
          <Button type="primary" icon={<PlusOutlined />} onClick={() => open(null)}>
            {t('watch.new')}
          </Button>
        }
      />
      <Table<Watchlist>
        rowKey="id"
        loading={q.isLoading}
        dataSource={q.data ?? []}
        columns={[
          { title: t('common:field.name'), render: (_, w) => <span dir="auto">{w.name}</span> },
          {
            title: t('watch.items'),
            render: (_, w) => (
              <Space wrap>
                {w.items.slice(0, 8).map((i, n) => (
                  <Tag key={n}>
                    {t(`watch.kind.${i.kind}`)}: <bdi>{i.kind === 'AREA' ? '⬡' : i.value}</bdi>
                  </Tag>
                ))}
                {w.items.length > 8 && <Tag>+{w.items.length - 8}</Tag>}
              </Space>
            ),
          },
          { title: t('common:field.status'), width: 100, render: (_, w) => <StatusTag value={w.status} /> },
          { title: t('common:field.updatedAt'), width: 170, render: (_, w) => <DateTime value={w.updated_at} /> },
          {
            title: '',
            width: 200,
            render: (_, w) => (
              <Space>
                <Button size="small" onClick={() => open(w)}>
                  {t('common:action.edit')}
                </Button>
                <ActionButton
                  label={w.status === 'ACTIVE' ? t('watch.pause') : t('watch.resume')}
                  button={{ size: 'small' }}
                  direct
                  onSubmit={(_, key) => biz.put(`/watchlists/${w.id}`, { status: w.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE', expected_version: w.version }, key)}
                  onDone={() => void q.refetch()}
                />
              </Space>
            ),
          },
        ]}
      />
      <Drawer open={editing !== undefined} width={960} title={editing ? editing.name : t('watch.new')} onClose={() => setEditing(undefined)} destroyOnHidden>
        <AntRow gutter={16}>
          <Col span={13}>
            <Form form={form} layout="vertical" onFinish={save}>
              <Form.Item name="name" label={t('common:field.name')} rules={[{ required: true, whitespace: true }]}>
                <Input maxLength={128} dir="auto" />
              </Form.Item>
              <Form.List name="items">
                {(items, { add, remove }) => (
                  <Card size="small" title={t('watch.items')}>
                    {items.map((it) => (
                      <Space key={it.key} align="baseline" wrap>
                        <Form.Item name={[it.name, 'kind']} rules={[{ required: true }]}>
                          <Select style={{ width: 120 }} options={KINDS.map((k) => ({ value: k, label: t(`watch.kind.${k}`) }))} />
                        </Form.Item>
                        <Form.Item noStyle shouldUpdate>
                          {() => {
                            const kind = form.getFieldValue(['items', it.name, 'kind']) as string;
                            const shape = form.getFieldValue(['items', it.name, 'shape']) as string;
                            if (kind !== 'AREA')
                              return (
                                <Form.Item name={[it.name, 'value']} rules={[{ required: true, whitespace: true }]}>
                                  <Input style={{ width: 260 }} dir="auto" placeholder={t(`watch.placeholder.${kind}`, { defaultValue: '' })} />
                                </Form.Item>
                              );
                            return (
                              <>
                                <Form.Item name={[it.name, 'shape']} initialValue="polygon">
                                  <Select style={{ width: 100 }} options={[{ value: 'polygon', label: t('watch.polygon') }, { value: 'circle', label: t('watch.circle') }]} />
                                </Form.Item>
                                <Form.Item name={[it.name, 'coords']} rules={[{ required: true }]}>
                                  <Input style={{ width: 220 }} dir="ltr" placeholder={shape === 'circle' ? 'lat, lng' : 'lng,lat; lng,lat; lng,lat'} />
                                </Form.Item>
                                {shape === 'circle' && (
                                  <Form.Item name={[it.name, 'radius_km']} rules={[{ required: true }]}>
                                    <InputNumber min={0.1} max={5000} addonAfter="km" />
                                  </Form.Item>
                                )}
                                <Button onClick={() => startDrawing(it.name)} style={{ marginBlockEnd: 24 }}>{t('rules.area.draw')}</Button>
                              </>
                            );
                          }}
                        </Form.Item>
                        <Button type="text" icon={<MinusCircleOutlined />} aria-label={t('common:action.delete')} onClick={() => remove(it.name)} />
                      </Space>
                    ))}
                    <Button type="dashed" icon={<PlusOutlined />} onClick={() => add({ kind: 'KEYWORD' })}>
                      {t('watch.addItem')}
                    </Button>
                  </Card>
                )}
              </Form.List>
              <Button type="primary" htmlType="submit" loading={busy} style={{ marginBlockStart: 12 }}>
                {t('common:action.save')}
              </Button>
            </Form>
          </Col>
          <Col span={11}>
            <MapView areas={preview} height={420} />
          </Col>
          <AreaPicker
            open={drawing !== null}
            initial={drawing?.initial ?? null}
            onCancel={() => setDrawing(null)}
            onOk={(a) => {
              if (drawing) setArea(drawing.index, a);
              setDrawing(null);
            }}
          />
        </AntRow>
      </Drawer>
    </>
  );
}

