import { api, getIfChanged } from '@basira/api';
import { useQuery } from '@tanstack/react-query';
import { Button, Checkbox, Input, Tooltip } from 'antd';
import type { FeatureCollection } from 'geojson';
import maplibregl from 'maplibre-gl';
import 'maplibre-gl/dist/maplibre-gl.css';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { areaRing, type Area } from '../components/MapView';
import { points, trails, type FeatureProps, type Payload } from './geojson';
import { S, styleOf, transformRequest, type SituationConfig } from './basemap';
import { addMarkers, flagName, markerName } from './icons';
import { loadVisible, VISIBLE_KEY } from './visible';
import { FAST_KEYS, LAYER_GROUPS, LAYERS, layerState, OWN_ALERTS, type LayerDef, type LayerState } from './layers';

export interface MapAlert {
  id: string;
  severity: string;
  title: string;
  lat: number;
  lng: number;
}

export interface MapTrack {
  key: string;
  severity: string;
  line: [number, number][];
  /** 在跳点处断开的几段线；给出时按这几段画，不用 line。 */
  segments?: [number, number][][];
  /** 指定颜色时不按严重程度着色（融合研判按航迹分色）。 */
  color?: string;
  selected?: boolean;
  /** 当前时刻的位置点。 */
  head?: [number, number] | null;
}

export interface BoxSelection {
  alertIds: string[];
  features: FeatureProps[];
}

export const SEVERITY_HEX: Record<string, string> = { critical: '#ff3b5c', high: '#ff8a3d', medium: '#f0c43a', low: '#5ea8ff' };

const FAST_MS = 30_000;
const SLOW_MS = 120_000;
const MOTION_MS = 2_000;
/** 图层数据在 fast 还是 slow 档：首选 FAST_KEYS，所选档里没有该字段时用另一档。 */
function tierOf(l: LayerDef, p: { fast: Payload; slow: Payload }): 'fast' | 'slow' {
  const tops = l.keys.map((k) => k.split('.')[0]);
  const prefer = tops.some((k) => FAST_KEYS.has(k)) ? 'fast' : 'slow';
  const other = prefer === 'fast' ? 'slow' : 'fast';
  return tops.some((k) => k in p[prefer]) || !tops.some((k) => k in p[other]) ? prefer : other;
}

function formatCoord(lng: number, lat: number): string {
  return `${Math.abs(lat).toFixed(3)}°${lat >= 0 ? 'N' : 'S'}  ${Math.abs(lng).toFixed(3)}°${lng >= 0 ? 'E' : 'W'}`;
}
const empty: FeatureCollection = { type: 'FeatureCollection', features: [] };

/** 视野范围（聚合服务按范围过滤密集图层），只取到 0.5 度；世界视图不带范围。 */
function bboxOf(map: maplibregl.Map): Record<string, number> | undefined {
  if (map.getZoom() < 3) return undefined;
  const b = map.getBounds();
  return { n: b.getNorth(), s: b.getSouth(), e: b.getEast(), w: b.getWest() };
}

/** 态势地图：底图和公开图层经信源服务，叠加本组织的告警位置、航迹和关注区域。地图不随 RTL 镜像（F6）。 */
export function SituationMap({
  alerts = [],
  tracks = [],
  areas = [],
  focus,
  height = 560,
  onAlert,
  onFeature,
  onBox,
  onTrack,
  fitKey,
}: {
  alerts?: MapAlert[];
  tracks?: MapTrack[];
  areas?: Area[];
  focus?: { lat: number; lng: number; at: number } | null;
  height?: number | string;
  onAlert?: (id: string) => void;
  onFeature?: (f: FeatureProps) => void;
  onBox?: (s: BoxSelection) => void;
  /** 点击航迹线或位置点。 */
  onTrack?: (key: string) => void;
  /** 值变化时缩放到全部航迹。 */
  fitKey?: string | number;
}) {
  const { t } = useTranslation('wb');
  const cfgQ = useQuery({
    queryKey: ['situation-config'],
    queryFn: () => api.get<SituationConfig>(`${S}/config`),
    retry: false,
    staleTime: 60_000,
    refetchInterval: 120_000,
  });
  const cfg = cfgQ.data;
  // 图层目录：本组织告警 + 48 个公开图层，各带本部署中的状态；可渲染的是状态为 on 的
  const catalogue = useMemo<{ def: LayerDef; state: LayerState }[]>(
    () => [
      { def: OWN_ALERTS, state: 'on' as LayerState },
      ...LAYERS.map((l) => ({ def: l, state: (cfg?.feed ? layerState(l, cfg.feed_layers) : l.blocked ? 'blocked' : 'off') as LayerState })),
    ],
    [cfg],
  );
  const layers = useMemo(() => catalogue.filter((c) => c.state === 'on').map((c) => c.def), [catalogue]);
  const [visible, setVisible] = useState<Set<string> | null>(() => loadVisible());
  const defaults = useMemo(() => new Set(layers.filter((l) => l.defaultVisible).map((l) => l.id)), [layers]);
  const shown = useMemo(() => visible ?? defaults, [visible, defaults]);
  const [panelOpen, setPanelOpen] = useState(false);
  const [layerQuery, setLayerQuery] = useState('');
  const [coord, setCoord] = useState<string | null>(null);
  const [counts, setCounts] = useState<Record<string, number>>({});
  const [feedState, setFeedState] = useState<{ at: number | null; error: boolean }>({ at: null, error: false });

  const ref = useRef<HTMLDivElement>(null);
  const mapRef = useRef<maplibregl.Map | null>(null);
  const [ready, setReady] = useState(0);
  const payload = useRef<{ fast: Payload; slow: Payload; fastAt: number; slowAt: number }>({
    fast: {},
    slow: {},
    fastAt: 0,
    slowAt: 0,
  });
  const etags = useRef<{ fast: string | null; slow: string | null }>({ fast: null, slow: null });
  const handlers = useRef({ onAlert, onFeature, onBox, onTrack });
  handlers.current = { onAlert, onFeature, onBox, onTrack };
  const layersRef = useRef<LayerDef[]>([]);
  layersRef.current = layers;
  const shownRef = useRef(shown);
  shownRef.current = shown;

  // 地图（配置变化时重建样式）
  const styleKey = cfg ? `${cfg.tiles}-${cfg.glyphs}-${cfg.tile_max_zoom}` : 'none';
  useEffect(() => {
    if (!ref.current || cfgQ.isLoading) return;
    const map = new maplibregl.Map({
      container: ref.current,
      style: styleOf(cfg),
      center: [52, 26],
      zoom: 3.2,
      minZoom: 1.5,
      maxZoom: Math.max(4, cfg?.tile_max_zoom ?? 17),
      boxZoom: false,
      attributionControl: { compact: true },
      transformRequest,
      renderWorldCopies: true,
    });
    map.addControl(new maplibregl.NavigationControl({ showCompass: true }), 'top-right');
    map.addControl(new maplibregl.ScaleControl({ unit: 'nautical' }), 'bottom-right');
    map.on('load', () => {
      setReady((n) => n + 1);
    });
    mapRef.current = map;
    return () => {
      map.remove();
      mapRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [styleKey, cfgQ.isLoading]);

  // 公开图层的数据源和图层（只建一次；可见性单独控制）
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready) return;
    const text = !!cfg?.glyphs;
    if (!map.getSource('sb-trails')) {
      map.addSource('sb-trails', { type: 'geojson', data: empty });
      // 尾迹与演示系统相同：各图层自己的颜色，所有缩放级别都显示
      map.addLayer({
        id: 'sb-trails',
        type: 'line',
        source: 'sb-trails',
        layout: { 'line-cap': 'round', 'line-join': 'round' },
        paint: { 'line-color': '#5ea8ff', 'line-width': ['interpolate', ['linear'], ['zoom'], 2, 0.7, 9, 2], 'line-opacity': 0.45 },
      });
    }
    const colors = layers.filter((l) => l.moving).flatMap((l) => [l.id, l.color]);
    if (colors.length) {
      map.setPaintProperty('sb-trails', 'line-color', ['match', ['get', 'layerId'], ...colors, '#5ea8ff'] as unknown as maplibregl.ExpressionSpecification);
    }
    addMarkers(map, layers);
    for (const l of layers) {
      if (l.overlay) continue;
      const src = `sb-${l.id}`;
      if (map.getSource(src)) continue;
      const image = markerName(l.id);
      // 与演示系统相同：都在 6 级以下聚合（航空器、船只也聚合）
      const cluster = true;
      map.addSource(src, { type: 'geojson', data: empty, cluster, clusterMinPoints: 5, clusterRadius: 32, clusterMaxZoom: 6 });
      if (cluster) {
        // 聚合与演示系统相同：图层图案放大显示，右上角小圆章写数量
        map.addLayer({
          id: `${src}-cluster`,
          type: 'symbol',
          source: src,
          filter: ['has', 'point_count'],
          layout: {
            'icon-image': image,
            'icon-size': ['step', ['get', 'point_count'], 0.9, 20, 1.05, 100, 1.2, 500, 1.35],
            'icon-allow-overlap': true,
            'icon-ignore-placement': true,
          },
        });
        map.addLayer({
          id: `${src}-badge`,
          type: 'circle',
          source: src,
          filter: ['has', 'point_count'],
          paint: {
            'circle-color': '#0a0e14',
            'circle-radius': ['step', ['get', 'point_count'], 7, 100, 8, 1000, 9],
            'circle-stroke-color': l.color,
            'circle-stroke-width': 1.5,
            'circle-translate': [10, -10],
            'circle-translate-anchor': 'viewport',
            'circle-opacity': 0.95,
          },
        });
        if (text) {
          map.addLayer({
            id: `${src}-count`,
            type: 'symbol',
            source: src,
            filter: ['has', 'point_count'],
            layout: {
              'text-field': ['get', 'point_count_abbreviated'],
              'text-size': ['step', ['get', 'point_count'], 9, 100, 10, 1000, 11],
              'text-font': ['Noto Sans Regular'],
              'text-allow-overlap': true,
              'text-ignore-placement': true,
            },
            paint: { 'text-color': '#ffffff', 'text-translate': [10, -10], 'text-translate-anchor': 'viewport' },
          });
        }
      }
      const size: maplibregl.ExpressionSpecification =
        l.icon === 'aircraft' || l.id === 'tracked_aircraft'
          ? ['interpolate', ['linear'], ['zoom'], 5, 0.8, 8, 1, 12, 2]
          : l.icon === 'vessel'
            ? ['interpolate', ['linear'], ['zoom'], 2, 0.35, 5, 0.55, 8, 0.8, 12, 1]
            : ['interpolate', ['linear'], ['zoom'], 2, 0.55, 8, 0.8, 12, 1];
      map.addLayer({
        id: `${src}-icon`,
        type: 'symbol',
        source: src,
        filter: ['!', ['has', 'point_count']],
        layout: {
          'icon-image': l.id === 'military_bases' ? ['concat', flagName(''), ['get', 'flag']] : image,
          'icon-size': size,
          'icon-allow-overlap': true,
          'icon-ignore-placement': true,
          'icon-rotate': l.moving || l.rotate ? ['get', 'bearing'] : 0,
          'icon-rotation-alignment': 'map',
          ...(text
            ? {
                'text-field': ['step', ['zoom'], '', 7, ['get', 'label']],
                'text-size': 10,
                'text-offset': [0, 2.15],
                'text-anchor': 'top',
                'text-max-width': 16,
                'text-optional': true,
                'text-font': ['Noto Sans Regular'],
              }
            : {}),
        },
        paint: {
          'icon-opacity': ['match', ['get', 'mode'], 'stale', 0.45, 1],
          ...(text ? { 'text-color': l.color, 'text-halo-color': '#0a0e14', 'text-halo-width': 1.5, 'text-halo-blur': 0.4 } : {}),
        },
      });
    }
    // 本组织的叠加层在最上面
    if (!map.getSource('ov-areas')) {
      map.addSource('ov-areas', { type: 'geojson', data: empty });
      map.addLayer({ id: 'ov-areas-fill', type: 'fill', source: 'ov-areas', paint: { 'fill-color': '#3ecf8e', 'fill-opacity': 0.07 } });
      map.addLayer({
        id: 'ov-areas-line',
        type: 'line',
        source: 'ov-areas',
        paint: { 'line-color': '#3ecf8e', 'line-width': 1.4, 'line-dasharray': [3, 2] },
      });
      map.addSource('ov-tracks', { type: 'geojson', data: empty });
      map.addLayer({
        id: 'ov-tracks',
        type: 'line',
        source: 'ov-tracks',
        paint: {
          'line-color': ['get', 'color'],
          'line-width': ['case', ['boolean', ['get', 'selected'], false], 4, 2],
          'line-opacity': ['case', ['boolean', ['get', 'selected'], false], 1, 0.85],
        },
      });
      map.addSource('ov-heads', { type: 'geojson', data: empty });
      map.addLayer({
        id: 'ov-heads',
        type: 'circle',
        source: 'ov-heads',
        paint: {
          'circle-radius': ['case', ['boolean', ['get', 'selected'], false], 7, 5],
          'circle-color': ['get', 'color'],
          'circle-stroke-color': '#ffffff',
          'circle-stroke-width': 1.5,
        },
      });
      map.addSource('ov-alerts', { type: 'geojson', data: empty });
      map.addLayer({
        id: 'ov-alerts-halo',
        type: 'circle',
        source: 'ov-alerts',
        paint: { 'circle-radius': 16, 'circle-color': ['get', 'color'], 'circle-opacity': 0.18, 'circle-blur': 0.4 },
      });
      map.addLayer({
        id: 'ov-alerts',
        type: 'circle',
        source: 'ov-alerts',
        paint: {
          'circle-radius': 6,
          'circle-color': ['get', 'color'],
          'circle-stroke-color': '#05090d',
          'circle-stroke-width': 2,
        },
      });
    } else {
      for (const id of ['ov-areas-fill', 'ov-areas-line', 'ov-tracks', 'ov-heads', 'ov-alerts-halo', 'ov-alerts']) map.moveLayer(id);
    }
  }, [ready, layers, cfg?.glyphs]);

  // 可见性
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready) return;
    for (const l of layers) {
      for (const suffix of ['-cluster', '-badge', '-count', '-icon']) {
        const id = `sb-${l.id}${suffix}`;
        if (map.getLayer(id)) map.setLayoutProperty(id, 'visibility', shown.has(l.id) ? 'visible' : 'none');
      }
    }
    // 本组织告警的位置和重点目标航迹（演示系统首页地图上都没有）一起受“本组织告警”控制
    for (const id of ['ov-alerts-halo', 'ov-alerts', 'ov-tracks', 'ov-heads']) {
      if (map.getLayer(id)) map.setLayoutProperty(id, 'visibility', shown.has(OWN_ALERTS.id) ? 'visible' : 'none');
    }
    // 只画显示中的图层的尾迹
    if (map.getLayer('sb-trails')) map.setFilter('sb-trails', ['in', ['get', 'layerId'], ['literal', layers.filter((l) => shown.has(l.id)).map((l) => l.id)]]);
  }, [ready, layers, shown]);

  // 把当前数据写入地图：移动的目标按航速外推
  const render = useCallback((onlyMoving: boolean) => {
    const map = mapRef.current;
    if (!map || !map.isStyleLoaded()) return;
    const p = payload.current;
    const now = Date.now();
    const next: Record<string, number> = {};
    const trailFeatures: FeatureCollection['features'] = [];
    for (const l of layersRef.current) {
      if (l.overlay) continue;
      if (onlyMoving && !l.moving) continue;
      const tier = tierOf(l, p);
      const data = p[tier];
      const fc = points(data, l, now, tier === 'fast' ? p.fastAt : p.slowAt);
      next[l.id] = fc.features.length;
      (map.getSource(`sb-${l.id}`) as maplibregl.GeoJSONSource | undefined)?.setData(fc);
      if (l.moving) trailFeatures.push(...trails(data, l).features);
    }
    (map.getSource('sb-trails') as maplibregl.GeoJSONSource | undefined)?.setData({ type: 'FeatureCollection', features: trailFeatures });
    if (!onlyMoving) setCounts(next);
  }, []);


  // 轮询：fast 30 秒，slow 2 分钟；带 ETag，未变化时不重画
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready || !cfg?.feed) return;
    let stopped = false;
    const ctrl = new AbortController();
    const pull = async (tier: 'fast' | 'slow') => {
      if (stopped || document.hidden) return;
      try {
        const r = await getIfChanged<Payload>(`${S}/live-data/${tier}`, bboxOf(map), etags.current[tier], ctrl.signal);
        if (stopped) return;
        etags.current[tier] = r.etag;
        if (r.changed && r.data) {
          payload.current[tier] = r.data;
          payload.current[tier === 'fast' ? 'fastAt' : 'slowAt'] = Date.now();
          render(false);
        }
        setFeedState({ at: Date.now(), error: false });
      } catch (e) {
        if ((e as Error).name !== 'AbortError' && !stopped) setFeedState((s) => ({ ...s, error: true }));
      }
    };
    void pull('fast');
    void pull('slow');
    const f = window.setInterval(() => void pull('fast'), FAST_MS);
    const s = window.setInterval(() => void pull('slow'), SLOW_MS);
    const m = window.setInterval(() => render(true), MOTION_MS);
    // 视野明显变化后重新取（范围按 0.5 度取整，小幅平移命中同一缓存）
    let timer = 0;
    const moved = () => {
      window.clearTimeout(timer);
      timer = window.setTimeout(() => {
        etags.current = { fast: null, slow: null };
        void pull('fast');
        void pull('slow');
      }, 1200);
    };
    map.on('moveend', moved);
    return () => {
      stopped = true;
      ctrl.abort();
      window.clearInterval(f);
      window.clearInterval(s);
      window.clearInterval(m);
      window.clearTimeout(timer);
      map.off('moveend', moved);
    };
  }, [ready, cfg?.feed, render]);

  useEffect(() => {
    if (ready) render(false);
  }, [ready, layers, render]);

  // 叠加层
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready) return;
    (map.getSource('ov-alerts') as maplibregl.GeoJSONSource | undefined)?.setData({
      type: 'FeatureCollection',
      features: alerts.map((a) => ({
        type: 'Feature',
        geometry: { type: 'Point', coordinates: [a.lng, a.lat] },
        properties: { alertId: a.id, title: a.title, color: SEVERITY_HEX[a.severity] ?? '#9aa4b2', severity: a.severity },
      })),
    });
    (map.getSource('ov-tracks') as maplibregl.GeoJSONSource | undefined)?.setData({
      type: 'FeatureCollection',
      features: tracks
        .filter((tr) => (tr.segments ? tr.segments.some((s) => s.length > 0) : tr.line.length > 1))
        .map((tr) => ({
          type: 'Feature' as const,
          geometry: tr.segments
            ? {
                type: 'MultiLineString' as const,
                // 只有一个点的段画成一个点（起点终点相同），maplibre 不接受单点线段
                coordinates: tr.segments.filter((s) => s.length > 0).map((s) => (s.length === 1 ? [s[0], s[0]] : s)),
              }
            : { type: 'LineString' as const, coordinates: tr.line },
          properties: { trackKey: tr.key, color: tr.color ?? SEVERITY_HEX[tr.severity] ?? '#9aa4b2', selected: !!tr.selected },
        }))
        // 选中的航迹画在最上面
        .sort((a, b) => Number(a.properties.selected) - Number(b.properties.selected)),
    });
    (map.getSource('ov-heads') as maplibregl.GeoJSONSource | undefined)?.setData({
      type: 'FeatureCollection',
      features: tracks
        .filter((tr) => tr.head)
        .map((tr) => ({
          type: 'Feature',
          geometry: { type: 'Point', coordinates: tr.head as [number, number] },
          properties: { trackKey: tr.key, color: tr.color ?? SEVERITY_HEX[tr.severity] ?? '#9aa4b2', selected: !!tr.selected },
        })),
    });
    (map.getSource('ov-areas') as maplibregl.GeoJSONSource | undefined)?.setData({
      type: 'FeatureCollection',
      features: areas
        .map(areaRing)
        .filter((r): r is number[][] => !!r)
        .map((ring) => ({ type: 'Feature', properties: {}, geometry: { type: 'Polygon', coordinates: [ring] } })),
    });
  }, [ready, alerts, tracks, areas]);

  useEffect(() => {
    const map = mapRef.current;
    if (map && ready && focus) map.flyTo({ center: [focus.lng, focus.lat], zoom: Math.max(map.getZoom(), 7), speed: 1.4 });
  }, [ready, focus]);

  // 缩放到全部航迹
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready || fitKey === undefined) return;
    const pts = tracks.flatMap((tr) => tr.line);
    if (!pts.length) return;
    const b = new maplibregl.LngLatBounds(pts[0], pts[0]);
    pts.forEach((p) => b.extend(p));
    map.fitBounds(b, { padding: 48, maxZoom: 9, duration: 600 });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [ready, fitKey]);

  // 点击：告警 → 告警详情；聚合 → 放大；目标 → 详情面板
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready) return;
    const clickable = () => [
      'ov-alerts',
      ...(handlers.current.onTrack ? ['ov-heads', 'ov-tracks'] : []),
      ...layersRef.current.flatMap((l) => [`sb-${l.id}-icon`, `sb-${l.id}-cluster`]).filter((id) => map.getLayer(id)),
    ];
    const click = (e: maplibregl.MapMouseEvent) => {
      const hit = map.queryRenderedFeatures(e.point, { layers: clickable() })[0];
      if (!hit) return;
      const p = hit.properties as Record<string, unknown>;
      if (hit.layer.id === 'ov-alerts') {
        handlers.current.onAlert?.(String(p.alertId));
      } else if (hit.layer.id === 'ov-heads' || hit.layer.id === 'ov-tracks') {
        handlers.current.onTrack?.(String(p.trackKey));
      } else if (p.cluster) {
        const src = map.getSource(hit.layer.source) as maplibregl.GeoJSONSource;
        void src.getClusterExpansionZoom(Number(p.cluster_id)).then((z) => {
          const g = hit.geometry as GeoJSON.Point;
          map.easeTo({ center: g.coordinates as [number, number], zoom: z });
        });
      } else {
        handlers.current.onFeature?.(p as unknown as FeatureProps);
      }
    };
    const hover = (e: maplibregl.MapMouseEvent) => {
      map.getCanvas().style.cursor = map.queryRenderedFeatures(e.point, { layers: clickable() }).length ? 'pointer' : '';
    };
    let frame = 0;
    const track = (e: maplibregl.MapMouseEvent) => {
      if (frame) return;
      frame = window.requestAnimationFrame(() => {
        frame = 0;
        setCoord(formatCoord(e.lngLat.wrap().lng, e.lngLat.lat));
      });
    };
    const leave = () => setCoord(null);
    map.on('click', click);
    map.on('mousemove', hover);
    map.on('mousemove', track);
    map.getCanvas().addEventListener('mouseleave', leave);
    return () => {
      window.cancelAnimationFrame(frame);
      map.off('click', click);
      map.off('mousemove', hover);
      map.off('mousemove', track);
      map.getCanvas().removeEventListener('mouseleave', leave);
    };
  }, [ready]);

  // 框选：按住 Shift 拖动，选中范围内的告警和目标
  const [box, setBox] = useState<{ x0: number; y0: number; x1: number; y1: number } | null>(null);
  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready) return;
    const canvas = map.getCanvasContainer();
    let start: maplibregl.Point | null = null;
    const pos = (e: MouseEvent) => {
      const r = canvas.getBoundingClientRect();
      return new maplibregl.Point(e.clientX - r.left - canvas.clientLeft, e.clientY - r.top - canvas.clientTop);
    };
    const move = (e: MouseEvent) => {
      if (!start) return;
      const p = pos(e);
      setBox({ x0: start.x, y0: start.y, x1: p.x, y1: p.y });
    };
    const up = (e: MouseEvent) => {
      document.removeEventListener('mousemove', move);
      document.removeEventListener('mouseup', up);
      map.dragPan.enable();
      const s = start;
      start = null;
      setBox(null);
      if (!s) return;
      const p = pos(e);
      if (Math.abs(p.x - s.x) < 4 && Math.abs(p.y - s.y) < 4) return;
      const ids = ['ov-alerts', ...layersRef.current.map((l) => `sb-${l.id}-icon`).filter((id) => map.getLayer(id))];
      const found = map.queryRenderedFeatures([s, p], { layers: ids });
      const alertIds = [...new Set(found.filter((f) => f.layer.id === 'ov-alerts').map((f) => String(f.properties.alertId)))];
      const seen = new Set<string>();
      const features = found
        .filter((f) => f.layer.id !== 'ov-alerts')
        .map((f) => f.properties as unknown as FeatureProps)
        .filter((f) => (seen.has(`${f.layerId}:${f.id}`) ? false : (seen.add(`${f.layerId}:${f.id}`), true)))
        .slice(0, 200);
      handlers.current.onBox?.({ alertIds, features });
    };
    const down = (e: MouseEvent) => {
      if (!e.shiftKey || e.button !== 0) return;
      e.preventDefault();
      e.stopPropagation();
      map.dragPan.disable();
      start = pos(e);
      document.addEventListener('mousemove', move);
      document.addEventListener('mouseup', up);
    };
    canvas.addEventListener('mousedown', down, true);
    return () => {
      canvas.removeEventListener('mousedown', down, true);
      document.removeEventListener('mousemove', move);
      document.removeEventListener('mouseup', up);
    };
  }, [ready]);

  const remember = (next: Set<string> | null) => {
    setVisible(next);
    try {
      if (next) window.localStorage.setItem(VISIBLE_KEY, JSON.stringify([...next]));
      else window.localStorage.removeItem(VISIBLE_KEY);
    } catch {
      /* 本机存储不可用时只在本页生效 */
    }
  };
  const toggle = (id: string, on: boolean) => {
    const next = new Set(shown);
    if (on) next.add(id);
    else next.delete(id);
    remember(next);
  };

  const publicCount = Object.entries(counts)
    .filter(([id]) => shown.has(id))
    .reduce((a, [, n]) => a + n, 0);
  const shownCount = layers.filter((l) => shown.has(l.id)).length;
  const q = layerQuery.trim().toLowerCase();
  const matches = (c: { def: LayerDef }) => !q || t(`situation.layer.${c.def.id}`).toLowerCase().includes(q) || c.def.id.includes(q);
  const connected = !!cfg?.feed && !feedState.error;

  return (
    <div className="basira-sitmap" style={{ height }}>
      <div ref={ref} dir="ltr" className="basira-sitmap-canvas" />
      {box && (
        <div
          className="basira-sitmap-box"
          style={{
            left: Math.min(box.x0, box.x1),
            top: Math.min(box.y0, box.y1),
            width: Math.abs(box.x1 - box.x0),
            height: Math.abs(box.y1 - box.y0),
          }}
        />
      )}
      <div className="basira-sitmap-dock">
        <div className="basira-sitmap-card" role="status" data-state={!cfg?.feed ? 'none' : connected ? 'live' : 'error'}>
          <span className="basira-sitmap-dot" aria-hidden />
          <div>
            <strong>{!cfg?.feed ? t('situation.noFeed') : connected ? t('situation.connected') : t('situation.feedError')}</strong>
            <span className="basira-sitmap-figures">
              {cfg?.feed ? <span>{t('situation.feedCount', { count: publicCount })}</span> : null}
            </span>
            {cfgQ.isError || (cfg && !cfg.tiles) ? <span className="basira-sitmap-warn">{t('situation.noBasemap')}</span> : null}
          </div>
        </div>
        <Button
          size="small"
          className="basira-sitmap-layers-btn"
          onClick={() => setPanelOpen((o) => !o)}
          aria-expanded={panelOpen}
          aria-controls="basira-sitmap-layers"
        >
          {t('situation.layersCount', { count: LAYERS.length })}
          <span className="basira-sitmap-count">{t('situation.shownCount', { count: shownCount })}</span>
        </Button>
        {panelOpen && (
          <div id="basira-sitmap-layers" className="basira-sitmap-layers">
            <div className="basira-sitmap-layers-tools">
              <Input
                size="small"
                allowClear
                value={layerQuery}
                onChange={(e) => setLayerQuery(e.target.value)}
                placeholder={t('situation.search')}
                aria-label={t('situation.search')}
              />
              <Button size="small" type="text" onClick={() => remember(null)} disabled={!visible}>
                {t('situation.reset')}
              </Button>
            </div>
            <div className="basira-sitmap-layers-scroll">
              {LAYER_GROUPS.map((g) => {
                const ls = catalogue.filter((c) => c.def.group === g && matches(c));
                if (!ls.length) return null;
                return (
                  <details key={g} open>
                    <summary>
                      {t(`situation.group.${g}`)}
                      <span className="basira-sitmap-count">
                        {ls.filter((c) => c.state === 'on' && shown.has(c.def.id)).length}/{ls.length}
                      </span>
                    </summary>
                    {ls.map(({ def: l, state }) => {
                      const n = l.id === OWN_ALERTS.id ? alerts.length : (counts[l.id] ?? 0);
                      return (
                        <div key={l.id} className="basira-sitmap-layer" data-state={state === 'on' && !n ? 'empty' : state}>
                          <Checkbox checked={state === 'on' && shown.has(l.id)} disabled={state !== 'on'} onChange={(e) => toggle(l.id, e.target.checked)}>
                            <span className="basira-sitmap-swatch" style={{ background: l.color }} />
                            {t(`situation.layer.${l.id}`)}
                          </Checkbox>
                          <span className="basira-sitmap-layer-note">
                            {state === 'blocked'
                              ? t(`situation.blocked.${l.blocked}`)
                              : state === 'off'
                                ? t('situation.state.off')
                                : n
                                  ? n.toLocaleString()
                                  : t('situation.state.empty')}
                          </span>
                        </div>
                      );
                    })}
                  </details>
                );
              })}
              {LAYER_GROUPS.every((g) => !catalogue.some((c) => c.def.group === g && matches(c))) && (
                <p className="basira-sitmap-layer-note">{t('situation.noMatch')}</p>
              )}
            </div>
          </div>
        )}
      </div>
      <div className="basira-sitmap-readout" dir="ltr">
        <span>{coord ?? t('situation.coordsHint')}</span>
        <Tooltip title={t('situation.boxHint')}>
          <span className="basira-sitmap-hint">{t('situation.boxShort')}</span>
        </Tooltip>
      </div>
    </div>
  );
}
