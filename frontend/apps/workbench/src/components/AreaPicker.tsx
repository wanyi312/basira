import { Alert, Button, InputNumber, Modal, Segmented, Space, Typography } from 'antd';
import type { FeatureCollection } from 'geojson';
import maplibregl from 'maplibre-gl';
import 'maplibre-gl/dist/maplibre-gl.css';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { transformRequest } from '../situation/basemap';
import { distanceKm } from './areaDraw';
import { areaRing, useMapStyle, type Area } from './MapView';

type Shape = 'polygon' | 'circle';

const DRAW = '#f5a524';

/**
 * 在地图上画区域：多边形逐点单击（至少 3 点），圆形先单击圆心、再单击边缘定半径（也可直接输入半径）。
 * 地图不随 RTL 镜像（F6）。
 */
export function AreaPicker({ open, initial, onCancel, onOk }: {
  open: boolean;
  initial?: Area | null;
  onCancel: () => void;
  onOk: (a: Area) => void;
}) {
  const { t } = useTranslation('wb');
  const { style, loading } = useMapStyle();
  // 弹窗内容晚于本组件挂载：用回调 ref，容器出现后再建地图
  const [el, setEl] = useState<HTMLDivElement | null>(null);
  const mapRef = useRef<maplibregl.Map | null>(null);
  const [ready, setReady] = useState(false);
  const [shape, setShape] = useState<Shape>('polygon');
  const [pts, setPts] = useState<number[][]>([]);
  const [center, setCenter] = useState<{ lat: number; lng: number } | null>(null);
  const [radius, setRadius] = useState<number | null>(null);
  const stateRef = useRef({ shape, center });
  stateRef.current = { shape, center };

  // 打开时载入已有的范围
  useEffect(() => {
    if (!open) return;
    if (initial?.polygon && initial.polygon.length >= 3) {
      setShape('polygon');
      setPts(initial.polygon.map((p) => [p[0], p[1]]));
      setCenter(null);
      setRadius(null);
    } else if (initial?.center && initial.radius_km) {
      setShape('circle');
      setCenter(initial.center);
      setRadius(initial.radius_km);
      setPts([]);
    } else {
      setPts([]);
      setCenter(null);
      setRadius(null);
    }
  }, [open, initial]);

  useEffect(() => {
    if (!open || !style || !el) return;
    const ring = initial ? areaRing(initial) : null;
    const map = new maplibregl.Map({
      container: el,
      style,
      center: ring ? (ring[0] as [number, number]) : [52, 26],
      zoom: ring ? 5 : 3.2,
      transformRequest,
      doubleClickZoom: false,
    });
    map.addControl(new maplibregl.NavigationControl({ showCompass: false }), 'top-right');
    map.getCanvas().style.cursor = 'crosshair';
    map.on('load', () => {
      const empty: FeatureCollection = { type: 'FeatureCollection', features: [] };
      map.addSource('draw', { type: 'geojson', data: empty });
      map.addLayer({ id: 'draw-fill', type: 'fill', source: 'draw', filter: ['==', '$type', 'Polygon'], paint: { 'fill-color': DRAW, 'fill-opacity': 0.15 } });
      map.addLayer({ id: 'draw-line', type: 'line', source: 'draw', filter: ['!=', '$type', 'Point'], paint: { 'line-color': DRAW, 'line-width': 2 } });
      map.addLayer({
        id: 'draw-pts', type: 'circle', source: 'draw', filter: ['==', '$type', 'Point'],
        paint: { 'circle-radius': 4, 'circle-color': DRAW, 'circle-stroke-color': '#000', 'circle-stroke-width': 1 },
      });
      if (ring) {
        const b = ring.reduce((acc, p) => acc.extend(p as [number, number]), new maplibregl.LngLatBounds(ring[0] as [number, number], ring[0] as [number, number]));
        map.fitBounds(b, { padding: 60, duration: 0, maxZoom: 9 });
      }
      setReady(true);
    });
    map.on('click', (e) => {
      const at = { lat: e.lngLat.lat, lng: e.lngLat.lng };
      const s = stateRef.current;
      if (s.shape === 'polygon') {
        setPts((p) => [...p, [at.lng, at.lat]]);
      } else if (!s.center) {
        setCenter(at);
        setRadius(null);
      } else {
        setRadius(Math.max(0.1, Math.round(distanceKm(s.center, at) * 10) / 10));
      }
    });
    mapRef.current = map;
    // 弹窗打开动画期间容器尺寸会变，随之重排
    const ro = new ResizeObserver(() => map.resize());
    ro.observe(el);
    return () => {
      ro.disconnect();
      map.remove();
      mapRef.current = null;
      setReady(false);
    };
  }, [open, el, style === null]); // eslint-disable-line react-hooks/exhaustive-deps

  const area: Area | null =
    shape === 'polygon'
      ? pts.length >= 3 ? { polygon: pts } : null
      : center && radius && radius > 0 ? { center, radius_km: radius } : null;

  // 画出当前的形状
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready) return;
    const features: FeatureCollection['features'] = [];
    if (shape === 'polygon') {
      if (pts.length >= 3) {
        features.push({ type: 'Feature', properties: {}, geometry: { type: 'Polygon', coordinates: [[...pts, pts[0]]] } });
      } else if (pts.length === 2) {
        features.push({ type: 'Feature', properties: {}, geometry: { type: 'LineString', coordinates: pts } });
      }
      pts.forEach((p) => features.push({ type: 'Feature', properties: {}, geometry: { type: 'Point', coordinates: p } }));
    } else if (center) {
      const ring = radius ? areaRing({ center, radius_km: radius }) : null;
      if (ring) features.push({ type: 'Feature', properties: {}, geometry: { type: 'Polygon', coordinates: [ring] } });
      features.push({ type: 'Feature', properties: {}, geometry: { type: 'Point', coordinates: [center.lng, center.lat] } });
    }
    (map.getSource('draw') as maplibregl.GeoJSONSource | undefined)?.setData({ type: 'FeatureCollection', features });
  }, [ready, shape, pts, center, radius]);

  const clear = () => {
    setPts([]);
    setCenter(null);
    setRadius(null);
  };

  return (
    <Modal
      open={open}
      title={t('rules.area.drawTitle')}
      width={880}
      onCancel={onCancel}
      onOk={() => area && onOk(area)}
      okButtonProps={{ disabled: !area }}
      okText={t('rules.area.use')}
      destroyOnHidden
    >
      <Space wrap style={{ marginBlockEnd: 8 }}>
        <Segmented<Shape>
          value={shape}
          onChange={(v) => {
            setShape(v);
            clear();
          }}
          options={[
            { value: 'polygon', label: t('rules.area.polygon') },
            { value: 'circle', label: t('rules.area.circle') },
          ]}
        />
        {shape === 'polygon' ? (
          <Button size="small" disabled={pts.length === 0} onClick={() => setPts((p) => p.slice(0, -1))}>
            {t('rules.area.undo')}
          </Button>
        ) : (
          <InputNumber size="small" min={0.1} max={5000} value={radius ?? undefined} onChange={(v) => setRadius(v ?? null)}
            addonBefore={t('rules.area.radius')} addonAfter="km" disabled={!center} />
        )}
        <Button size="small" onClick={clear}>{t('rules.area.clear')}</Button>
      </Space>
      <Typography.Paragraph type="secondary" style={{ marginBlockEnd: 8 }}>
        {shape === 'polygon' ? t('rules.area.hintPolygon', { count: pts.length }) : t(center ? 'rules.area.hintRadius' : 'rules.area.hintCenter')}
      </Typography.Paragraph>
      {loading ? (
        <div dir="ltr" style={{ height: 460, background: 'var(--basira-placeholder-bg)' }} />
      ) : !style ? (
        <Alert type="warning" showIcon message={t('map.notConfigured')} />
      ) : (
        <div ref={setEl} dir="ltr" style={{ height: 460, borderRadius: 6 }} />
      )}
    </Modal>
  );
}
