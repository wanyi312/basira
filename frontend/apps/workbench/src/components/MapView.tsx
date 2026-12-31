import { api } from '@basira/api';
import { useQuery } from '@tanstack/react-query';
import { Empty } from 'antd';
import maplibregl from 'maplibre-gl';
import 'maplibre-gl/dist/maplibre-gl.css';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { S, styleOf, transformRequest, type SituationConfig } from '../situation/basemap';

/** 关注区域：多边形 [[lng,lat],...] 或圆心 + 半径。 */
export interface Area {
  polygon?: number[][];
  center?: { lat: number; lng: number };
  radius_km?: number;
}

export interface MapPoint {
  lat: number;
  lng: number;
  label: string;
  color?: string;
}

/** 自建矢量瓦片的样式地址（7.3）。未配置时用态势地图的底图（经信源服务代理，浏览器不直接访问外部地图服务，F7）。 */
const STYLE_URL = import.meta.env.VITE_MAP_STYLE as string | undefined;

/** 地图样式：自建矢量瓦片，否则态势地图的底图；都没有时为 null。 */
export function useMapStyle(): { style: string | maplibregl.StyleSpecification | null; loading: boolean } {
  const q = useQuery({
    queryKey: ['situation-config'],
    queryFn: () => api.get<SituationConfig>(`${S}/config`),
    enabled: !STYLE_URL,
    retry: false,
    staleTime: 60_000,
  });
  if (STYLE_URL) return { style: STYLE_URL, loading: false };
  return { style: q.data?.tiles ? styleOf(q.data) : null, loading: q.isLoading };
}

export function circle(center: { lat: number; lng: number }, radiusKm: number, steps = 48): number[][] {
  const out: number[][] = [];
  const R = 6371;
  const lat = (center.lat * Math.PI) / 180;
  const lng = (center.lng * Math.PI) / 180;
  const d = radiusKm / R;
  for (let i = 0; i <= steps; i++) {
    const b = (2 * Math.PI * i) / steps;
    const la = Math.asin(Math.sin(lat) * Math.cos(d) + Math.cos(lat) * Math.sin(d) * Math.cos(b));
    const lo = lng + Math.atan2(Math.sin(b) * Math.sin(d) * Math.cos(lat), Math.cos(d) - Math.sin(lat) * Math.sin(la));
    out.push([(lo * 180) / Math.PI, (la * 180) / Math.PI]);
  }
  return out;
}

export function areaRing(a: Area): number[][] | null {
  if (a.polygon && a.polygon.length >= 3) {
    const ring = a.polygon.map((p) => [p[0], p[1]]);
    const [f, l] = [ring[0], ring[ring.length - 1]];
    if (f[0] !== l[0] || f[1] !== l[1]) ring.push(f);
    return ring;
  }
  if (a.center && a.radius_km) return circle(a.center, a.radius_km);
  return null;
}

/** 地图不随 RTL 镜像（F6）。 */
export function MapView({ areas = [], points = [], height = 360 }: { areas?: Area[]; points?: MapPoint[]; height?: number }) {
  const { t } = useTranslation('wb');
  // 抽屉、弹窗中的内容可能晚挂载：用回调 ref，容器出现后再建地图
  const [el, setEl] = useState<HTMLDivElement | null>(null);
  const mapRef = useRef<maplibregl.Map | null>(null);
  const markers = useRef<maplibregl.Marker[]>([]);
  const { style, loading } = useMapStyle();
  const [mapN, setMapN] = useState(0);

  useEffect(() => {
    if (!style || !el) return;
    const map = new maplibregl.Map({ container: el, style, center: [45, 25], zoom: 3, transformRequest });
    mapRef.current = map;
    setMapN((n) => n + 1);
    const ro = new ResizeObserver(() => map.resize());
    ro.observe(el);
    return () => {
      ro.disconnect();
      map.remove();
      mapRef.current = null;
    };
  }, [el, style === null]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    const map = mapRef.current;
    if (!map) return;
    const draw = () => {
      const fc = {
        type: 'FeatureCollection' as const,
        features: areas
          .map(areaRing)
          .filter((r): r is number[][] => !!r)
          .map((ring) => ({ type: 'Feature' as const, properties: {}, geometry: { type: 'Polygon' as const, coordinates: [ring] } })),
      };
      const src = map.getSource('areas') as maplibregl.GeoJSONSource | undefined;
      if (src) {
        src.setData(fc);
      } else {
        map.addSource('areas', { type: 'geojson', data: fc });
        map.addLayer({ id: 'areas-fill', type: 'fill', source: 'areas', paint: { 'fill-color': '#1f5fbf', 'fill-opacity': 0.12 } });
        map.addLayer({ id: 'areas-line', type: 'line', source: 'areas', paint: { 'line-color': '#1f5fbf', 'line-width': 1.5 } });
      }
      markers.current.forEach((m) => m.remove());
      markers.current = points.map((p) =>
        new maplibregl.Marker({ color: p.color ?? '#cf1322' })
          .setLngLat([p.lng, p.lat])
          .setPopup(new maplibregl.Popup().setText(p.label))
          .addTo(map),
      );
    };
    if (map.isStyleLoaded()) draw();
    else map.once('load', draw);
  }, [areas, points, mapN]);

  if (loading) return <div dir="ltr" style={{ height, background: 'var(--basira-placeholder-bg)' }} />;
  if (!style) {
    return (
      <div dir="ltr" style={{ height, display: 'flex', alignItems: 'center', justifyContent: 'center', background: 'var(--basira-placeholder-bg)' }}>
        <Empty description={t('map.notConfigured')} />
      </div>
    );
  }
  return <div ref={setEl} dir="ltr" style={{ height, borderRadius: 6 }} />;
}
