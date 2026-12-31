import type { Area } from './MapView';

/** 两点间大圆距离（公里）。 */
export function distanceKm(a: { lat: number; lng: number }, b: { lat: number; lng: number }): number {
  const R = 6371;
  const dLat = ((b.lat - a.lat) * Math.PI) / 180;
  const dLng = ((b.lng - a.lng) * Math.PI) / 180;
  const h = Math.sin(dLat / 2) ** 2 + Math.cos((a.lat * Math.PI) / 180) * Math.cos((b.lat * Math.PI) / 180) * Math.sin(dLng / 2) ** 2;
  return 2 * R * Math.asin(Math.min(1, Math.sqrt(h)));
}

const r4 = (n: number) => Math.round(n * 1e4) / 1e4;

/** 选好的区域 → 规则“位置”条件的界面值（与手工输入的格式相同：多边形“经度, 纬度; …”，圆形“纬度, 经度”+ 半径）。 */
export function areaToCondition(a: Area): { op: 'within_polygon' | 'within_km'; value: string; radius_km?: number } | null {
  if (a.polygon && a.polygon.length >= 3) {
    return { op: 'within_polygon', value: a.polygon.map((p) => `${r4(p[0])}, ${r4(p[1])}`).join('; ') };
  }
  if (a.center && a.radius_km && a.radius_km > 0) {
    return { op: 'within_km', value: `${r4(a.center.lat)}, ${r4(a.center.lng)}`, radius_km: Math.round(a.radius_km * 10) / 10 };
  }
  return null;
}

/** 规则“位置”条件的界面值 → 区域（在地图上显示已有的范围）；格式不对时为 null。 */
export function conditionToArea(op: string | undefined, value: unknown, radiusKm?: number): Area | null {
  if (typeof value !== 'string' || !value.trim()) return null;
  const nums = (s: string) => s.split(/[,\s]+/).filter(Boolean).map(Number);
  if (op === 'within_polygon') {
    const pts = value.split(';').map((p) => nums(p)).filter((p) => p.length === 2 && p.every(Number.isFinite));
    return pts.length >= 3 ? { polygon: pts } : null;
  }
  if (op === 'within_km') {
    const [lat, lng] = nums(value);
    return Number.isFinite(lat) && Number.isFinite(lng) && radiusKm ? { center: { lat, lng }, radius_km: radiusKm } : null;
  }
  return null;
}

/** 关注范围中的区域，带名称（“关注范围名 · 区域 n”），供规则选用。 */
export interface NamedArea {
  key: string;
  watchlist: string;
  index: number;
  area: Area;
}

export function watchAreas(lists: { id: string; name: string; status?: string; items?: { kind: string; area?: Area }[] }[]): NamedArea[] {
  const out: NamedArea[] = [];
  for (const w of lists) {
    if (w.status && w.status !== 'ACTIVE') continue;
    let n = 0;
    for (const it of w.items ?? []) {
      if (it.kind !== 'AREA' || !it.area) continue;
      n += 1;
      out.push({ key: `${w.id}#${n}`, watchlist: w.name, index: n, area: it.area });
    }
  }
  return out;
}
