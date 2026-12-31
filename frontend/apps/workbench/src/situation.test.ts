import { describe, expect, it } from 'vitest';
import { loadVisible } from './situation/visible';
import { coordinates, points, project, safeUrl, trails } from './situation/geojson';
import { availableLayers, LAYER_GROUPS, LAYERS, layerState, OWN_ALERTS } from './situation/layers';
import zh from '../../../packages/i18n/src/locales/zh-CN/wb.json';
import en from '../../../packages/i18n/src/locales/en/wb.json';
import ar from '../../../packages/i18n/src/locales/ar/wb.json';

const layer = (id: string) => LAYERS.find((l) => l.id === id)!;

describe('situation geojson', () => {
  it('reads the coordinate shapes the feed uses', () => {
    expect(coordinates({ lat: 25, lng: 55 })).toEqual([55, 25]);
    expect(coordinates({ coords: [25, 55] })).toEqual([55, 25]);
    expect(coordinates({ geometry: { type: 'Point', coordinates: [55, 25] } })).toEqual([55, 25]);
    expect(coordinates({ location: { latitude: 25, longitude: 55 } })).toEqual([55, 25]);
    expect(coordinates({ lat: 95, lng: 55 })).toBeNull();
    expect(coordinates({})).toBeNull();
  });

  it('projects moving aircraft along their heading, capped', () => {
    const now = 1_000_000_000_000;
    const r = { lat: 0, lng: 0, heading: 90, speed_knots: 360, alt: 30000, _seen_at: (now - 30_000) / 1000 };
    const p = project(r, now, now)!;
    expect(p.mode).toBe('predicted');
    expect(p.at[1]).toBeCloseTo(0, 5);
    // 360 kt × 30 s ≈ 5.56 km ≈ 0.05°
    expect(p.at[0]).toBeGreaterThan(0.045);
    expect(p.at[0]).toBeLessThan(0.055);
    const stale = project({ ...r, _seen_at: (now - 600_000) / 1000 }, now, now)!;
    expect(stale.mode).toBe('stale');
    // 外推不超过 150 秒：360 kt × 150 s ≈ 0.25°
    expect(stale.at[0]).toBeLessThan(0.26);
    // 100 秒前的位置（OpenSky 刷新 + 缓存 + 拉取间隔的常见延迟）仍在外推
    expect(project({ ...r, _seen_at: (now - 100_000) / 1000 }, now, now)!.mode).toBe('predicted');
    // 地面上的飞机不外推
    expect(project({ ...r, alt: 0 }, now, now)!.mode).toBe('reported');
  });

  it('splits correlations and contradictions and keeps only http links', () => {
    const payload = {
      correlations: [
        { type: 'contradiction', lat: 1, lng: 2, title: 'A', url: 'javascript:alert(1)' },
        { type: 'alignment', lat: 3, lng: 4, title: 'B', url: 'https://example.org/b' },
      ],
    };
    const c = points(payload, layer('contradictions'));
    expect(c.features.map((f) => f.properties.label)).toEqual(['A']);
    expect(c.features[0].properties.url).toBe('');
    const k = points(payload, layer('correlations'));
    expect(k.features.map((f) => f.properties.label)).toEqual(['B']);
    expect(k.features[0].properties.url).toBe('https://example.org/b');
    expect(safeUrl('ftp://x')).toBe('');
  });

  it('builds trails ending at the current position', () => {
    const fc = trails({ military_flights: [{ lat: 2, lng: 2, trail: [[0, 0], [1, 1]] }] }, layer('military_aircraft'));
    expect(fc.features[0].geometry.coordinates).toEqual([[0, 0], [1, 1], [2, 2]]);
  });

  it('breaks trails at impossible jumps', () => {
    // 用户贴出的实例：ZABEEL03（占位地址 000001），尾迹在迪拜绕圈，62 秒后跳到釜山，又跳回迪拜
    const trail = [
      [24.60262, 55.3781, 7010.4, 1798502435],
      [24.57821, 55.47331, 7010.4, 1798502548],
      [24.81624, 55.43263, 7010.4, 1798502793],
      [24.83699, 55.22218, 7010.4, 1798502968],
      [24.74021, 55.17697, 7010.4, 1798503028],
      [35.08838, 128.6883, 335.3, 1798503090],
      [35.06426, 128.70483, 304.8, 1798503154],
      [24.83119, 55.34154, 0, 1798503328],
    ];
    const now = 1798503388 * 1000;
    const fc = trails({ military_flights: [{ lat: 24.707068, lng: 55.234924, trail }] }, layer('military_aircraft'), now);
    // 迪拜 5 点一段、釜山 2 点一段、跳回后的点接当前位置一段
    expect(fc.features.map((f) => f.geometry.coordinates.length)).toEqual([5, 2, 2]);
    expect(fc.features.every((f) => f.geometry.coordinates.every(([lng]) => lng < 60 || lng > 120))).toBe(true);
  });

  it('offers only the layers the feed has switched on', () => {
    const ids = availableLayers(['flights', 'earthquakes']).map((l) => l.id);
    expect(ids).toContain('commercial_aircraft');
    expect(ids).toContain('earthquakes');
    expect(ids).toContain('news');
    expect(ids).not.toContain('vessels');
  });
});

describe('own layers', () => {
  it('has no own-tracks layer: only our alerts overlay, never a feed layer', () => {
    expect(LAYERS.some((l) => l.id === 'own_tracks')).toBe(false);
    expect(availableLayers([]).some((l) => l.own)).toBe(false);
    expect(OWN_ALERTS.overlay).toBe(true);
  });
});

describe('layer catalogue', () => {
  it('matches the demo catalogue: 48 public layers in 10 groups, plus our alerts', () => {
    expect(LAYERS).toHaveLength(48);
    expect(new Set(LAYERS.map((l) => l.id)).size).toBe(48);
    expect(new Set(LAYERS.map((l) => l.group)).size).toBe(10);
    expect(LAYER_GROUPS[0]).toBe('own');
    for (const g of new Set(LAYERS.map((l) => l.group))) expect(LAYER_GROUPS).toContain(g);
  });

  it('names every layer and group in all three languages', () => {
    for (const dict of [zh, en, ar] as { situation: { layer: Record<string, string>; group: Record<string, string> } }[]) {
      for (const l of [...LAYERS, OWN_ALERTS]) expect(dict.situation.layer[l.id], l.id).toBeTruthy();
      for (const g of LAYER_GROUPS) expect(dict.situation.group[g], g).toBeTruthy();
    }
  });

  it('reports each layer as on, off (feed switch not enabled) or blocked (kept off on purpose)', () => {
    const byId = (id: string) => LAYERS.find((l) => l.id === id)!;
    expect(layerState(byId('commercial_aircraft'), ['flights'])).toBe('on');
    expect(layerState(byId('wastewater'), ['flights'])).toBe('off');
    expect(layerState(byId('trains'), [])).toBe('on');
    // 摄像头会让浏览器加载外部图片，Meshtastic 需要加入公共网络：即使开关打开也不显示
    expect(layerState(byId('cctv'), ['cctv'])).toBe('blocked');
    expect(layerState(byId('meshtastic'), ['sigint_meshtastic'])).toBe('blocked');
    expect(availableLayers(['cctv', 'sigint_meshtastic']).some((l) => l.blocked)).toBe(false);
    expect(layerState(OWN_ALERTS, [])).toBe('on');
  });
});

describe('map markers (same artwork as the demo)', () => {
  it('draws aircraft by type and falls back to the yellow warning triangle', async () => {
    const { markerSvg } = await import('./situation/icons');
    const byId = (id: string) => LAYERS.find((l) => l.id === id)!;
    expect(markerSvg(byId('commercial_aircraft'))).toContain('#0891b2');
    expect(markerSvg(byId('military_aircraft'))).toContain('#f59e0b');
    // 图标与图层颜色（尾迹、标签、聚合圆圈、面板色点）一致
    for (const id of ['commercial_aircraft', 'private_aircraft', 'private_jets', 'military_aircraft', 'tracked_aircraft']) {
      expect(markerSvg(byId(id)), id).toContain(byId(id).color);
    }
    expect(markerSvg(byId('vessels'))).toContain('#3b82f6');
    expect(markerSvg(byId('earthquakes'))).toContain('fill="yellow"');
    expect(OWN_ALERTS.defaultVisible).toBe(false);
  });

  it('maps military base countries to flag codes', async () => {
    const { flagCode } = await import('./situation/icons');
    expect(flagCode('United States')).toBe('us');
    expect(flagCode('Guam')).toBe('us');
    expect(flagCode('Taiwan')).toBe('cn');
    expect(flagCode('Atlantis')).toBe('un');
    expect(flagCode('')).toBe('un');
  });
});

describe('trails', () => {
  it('draws each aircraft trail under its own layer', () => {
    const commercial = LAYERS.find((l) => l.id === 'commercial_aircraft')!;
    const payload = {
      commercial_flights: [
        { icao24: '06A0BD', callsign: 'QTR975', lat: 25.1, lng: 54.3, trail: [[25.0, 54.6]] },
        { icao24: '4ca123', callsign: 'RYR1', lat: 50, lng: 5, trail: [[50.1, 5.1]] },
      ],
    };
    expect(points(payload, commercial).features).toHaveLength(2);
    expect(trails(payload, commercial).features.map((f) => f.properties.layerId)).toEqual(['commercial_aircraft', 'commercial_aircraft']);
  });
});

describe('saved layer choice', () => {
  const store = (init: Record<string, string>) => {
    const m = new Map(Object.entries(init));
    return { getItem: (k: string) => m.get(k) ?? null, setItem: (k: string, v: string) => void m.set(k, v), removeItem: (k: string) => void m.delete(k), m };
  };
  it('drops the removed own-tracks layer when migrating the v2 choice, keeps the rest', () => {
    const s = store({ 'basira.sitmap.visible.v2': JSON.stringify(['own_tracks', 'commercial_aircraft', 'vessels']) });
    expect([...loadVisible(s)!]).toEqual(['commercial_aircraft', 'vessels']);
    expect(s.m.has('basira.sitmap.visible.v2')).toBe(false);
    // 之后以 v3 为准
    s.setItem('basira.sitmap.visible.v3', JSON.stringify(['vessels']));
    expect([...loadVisible(s)!]).toEqual(['vessels']);
    expect(loadVisible(store({}))).toBeNull();
  });
  it('omits missing values from feature details', () => {
    const commercial = LAYERS.find((l) => l.id === 'commercial_aircraft')!;
    const fc = points({ commercial_flights: [{ icao24: '70c148', lat: 25.49, lng: 53.59, squawk: undefined, callsign: 'X1' }] }, commercial);
    expect(fc.features[0].properties.raw).not.toContain('undefined');
  });
});
