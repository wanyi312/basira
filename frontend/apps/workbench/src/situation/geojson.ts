import type { Feature, FeatureCollection, LineString, Point } from 'geojson';
import { flagCode } from './icons';
import type { LayerDef } from './layers';
import { isJump } from '../fusion';

/** 态势聚合服务返回的数据（各图层一个字段）。 */
export type Payload = Record<string, unknown>;
type Rec = Record<string, unknown>;

export interface FeatureProps {
  id: string;
  layerId: string;
  label: string;
  source: string;
  description: string;
  timestamp: string;
  bearing: number;
  speedKt: number;
  altitude: number | null;
  url: string;
  /** 军事基地所属国家的旗帜代码（其他图层为空）。 */
  flag: string;
  /** 外推位置：reported（报告位置）、predicted（按航速外推）、stale（超过外推上限）。 */
  mode: 'reported' | 'predicted' | 'stale';
  raw: string;
}

const num = (v: unknown): number | null => {
  const n = typeof v === 'number' ? v : typeof v === 'string' && v.trim() ? Number(v) : NaN;
  return Number.isFinite(n) ? n : null;
};

const valid = (lng: number | null, lat: number | null): [number, number] | null =>
  lng === null || lat === null || Math.abs(lat) > 90 || Math.abs(lng) > 180 ? null : [lng, lat];

/** 各数据源的坐标写法不同：coordinates / geometry / coords[lat,lng] / lat+lng / location / position。 */
export function coordinates(r: Rec): [number, number] | null {
  const geom = r.geometry && typeof r.geometry === 'object' ? (r.geometry as Rec) : null;
  const direct = Array.isArray(r.coordinates) ? r.coordinates : geom?.type === 'Point' && Array.isArray(geom.coordinates) ? geom.coordinates : null;
  if (direct && direct.length >= 2) {
    const p = valid(num(direct[0]), num(direct[1]));
    if (p) return p;
  }
  if (Array.isArray(r.coords) && r.coords.length >= 2) {
    const p = valid(num(r.coords[1]), num(r.coords[0]));
    if (p) return p;
  }
  const loc = r.location && typeof r.location === 'object' ? (r.location as Rec) : {};
  const pos = r.position && typeof r.position === 'object' ? (r.position as Rec) : {};
  return valid(
    num(r.lng ?? r.lon ?? r.longitude ?? loc.lng ?? loc.lon ?? loc.longitude ?? pos.lng ?? pos.lon ?? pos.longitude),
    num(r.lat ?? r.latitude ?? loc.lat ?? loc.latitude ?? pos.lat ?? pos.latitude),
  );
}

function timeMs(v: unknown): number | null {
  if (typeof v === 'number') return v < 10_000_000_000 ? v * 1000 : v;
  if (typeof v !== 'string' || !v.trim()) return null;
  const t = Date.parse(v);
  return Number.isFinite(t) ? t : null;
}

/**
 * 公开图层外推的上限：聚合服务约每 60 秒刷新一次 OpenSky，信源服务缓存 10 秒，浏览器每 30 秒拉取一次，
 * 位置到达页面时常已是 60–100 秒前的数据；超过此值才标为“位置可能过期”。
 */
export const MAX_EXTRAPOLATE_SECONDS = 150;

/** 按航向、航速把报告位置外推到当前时间（最多外推 maxSeconds 秒），航迹之间刷新时目标仍在移动。 */
export function project(r: Rec, nowMs: number, fallbackAt: number, maxSeconds = MAX_EXTRAPOLATE_SECONDS): { at: [number, number]; mode: FeatureProps['mode'] } | null {
  const p = coordinates(r);
  if (!p) return null;
  const speed = num(r.speed_knots ?? r.sog);
  const bearing = num(r.true_track ?? r.heading ?? r.course ?? r.cog);
  const alt = num(r.alt ?? r.altitude ?? r.altitude_ft);
  const seenAt = timeMs(r._seen_at ?? r.position_updated_at ?? r.last_updated ?? r.timestamp) ?? fallbackAt;
  if (speed === null || speed <= 0 || bearing === null || (alt !== null && alt <= 100)) return { at: p, mode: 'reported' };
  const age = Math.max(0, (nowMs - seenAt) / 1000);
  if (age < 1) return { at: p, mode: 'reported' };
  const d = (speed * 0.5144 * Math.min(age, maxSeconds)) / 6_371_000;
  const b = (bearing * Math.PI) / 180;
  const la = (p[1] * Math.PI) / 180;
  const lo = (p[0] * Math.PI) / 180;
  const la2 = Math.asin(Math.sin(la) * Math.cos(d) + Math.cos(la) * Math.sin(d) * Math.cos(b));
  const lo2 = lo + Math.atan2(Math.sin(b) * Math.sin(d) * Math.cos(la), Math.cos(d) - Math.sin(la) * Math.sin(la2));
  return { at: [((((lo2 * 180) / Math.PI) + 540) % 360) - 180, (la2 * 180) / Math.PI], mode: age > maxSeconds ? 'stale' : 'predicted' };
}

const nested = (src: unknown, path: string): unknown =>
  path.split('.').reduce<unknown>((v, k) => (v && typeof v === 'object' ? (v as Rec)[k] : undefined), src);

function normalize(v: unknown): Rec | null {
  if (!v || typeof v !== 'object' || Array.isArray(v)) return null;
  const r = v as Rec;
  if (r.type === 'Feature' && r.properties && typeof r.properties === 'object') return { ...(r.properties as Rec), id: r.id, geometry: r.geometry };
  return r;
}

export function records(payload: Payload, def: LayerDef): Rec[] {
  const out: Rec[] = [];
  for (const key of def.keys) {
    const v = nested(payload, key);
    const list = Array.isArray(v) ? v : v && typeof v === 'object' && Array.isArray((v as Rec).features) ? ((v as Rec).features as unknown[]) : [];
    for (const item of list) {
      const r = normalize(item);
      if (r && matches(r, def)) out.push(r);
    }
  }
  return out;
}

function matches(r: Rec, def: LayerDef): boolean {
  if (!def.match) return true;
  const values = def.match.values.map((x) => x.toLowerCase());
  const hit = def.match.fields.some((f) => {
    const c = nested(r, f);
    return c !== undefined && c !== null && values.some((x) => String(c).toLowerCase().includes(x));
  });
  return def.match.exclude ? !hit : hit;
}

const text = (r: Rec, keys: string[], fallback = ''): string => {
  for (const k of keys) {
    const v = r[k];
    if (typeof v === 'string' && v.trim()) return v.trim();
    if (typeof v === 'number') return String(v);
  }
  return fallback;
};

const firstOf = (r: Rec, key: string): string => (Array.isArray(r[key]) && typeof (r[key] as unknown[])[0] === 'string' ? ((r[key] as string[])[0]) : '');

/** 详情面板显示的原始字段：最多 32 个，嵌套两层。 */
function compactRaw(r: Rec): string {
  const c = (v: unknown, depth: number): unknown => {
    if (v === null || ['string', 'number', 'boolean'].includes(typeof v)) return v;
    if (depth >= 2) return Array.isArray(v) ? `[${v.length}]` : '{…}';
    if (Array.isArray(v)) return v.slice(0, 8).map((x) => c(x, depth + 1));
    if (v && typeof v === 'object') return Object.fromEntries(Object.entries(v as Rec).slice(0, 12).map(([k, x]) => [k, c(x, depth + 1)]));
    return String(v);
  };
  try {
    // 没有值的字段不列出（否则 undefined 会显示成字符串 "undefined"）
    return JSON.stringify(
      Object.fromEntries(
        Object.entries(r)
          .filter(([, v]) => v !== undefined)
          .slice(0, 32)
          .map(([k, v]) => [k, c(v, 0)]),
      ),
    );
  } catch {
    return '{}';
  }
}

/** 外部链接只保留 http(s)。 */
export function safeUrl(v: string): string {
  try {
    const u = new URL(v);
    return u.protocol === 'http:' || u.protocol === 'https:' ? u.toString() : '';
  } catch {
    return '';
  }
}

export function points(
  payload: Payload,
  def: LayerDef,
  nowMs?: number,
  receivedAt?: number,
): FeatureCollection<Point, FeatureProps> {
  const features: Feature<Point, FeatureProps>[] = [];
  const maritime = def.id === 'vessels';
  const labelKeys = maritime
    ? ['name', 'vessel_name', 'callsign', 'mmsi', 'id']
    : ['callsign', 'title_translated', 'name', 'title', 'headline', 'place', 'shortName', 'id', 'icao24', 'mmsi'];
  records(payload, def)
    .slice(0, def.maxPoints ?? 3000)
    .forEach((r, i) => {
      const moved = def.moving && nowMs !== undefined ? project(r, nowMs, receivedAt ?? nowMs, def.extrapolateSeconds) : null;
      const at = moved?.at ?? coordinates(r);
      if (!at) return;
      const id = text(r, ['id', 'icao24', 'mmsi', 'shortName'], `${def.id}-${i}`);
      features.push({
        type: 'Feature',
        id: undefined,
        geometry: { type: 'Point', coordinates: at },
        properties: {
          id,
          layerId: def.id,
          label: text(r, labelKeys, firstOf(r, '_headlines_list') || id),
          source: text(r, ['source', 'type', 'category']),
          description: text(r, ['description_translated', 'summary', 'description', 'desc', 'status', 'comment', 'location', 'mission'], firstOf(r, '_snippets_list')),
          timestamp: text(r, ['published', 'pub_date', 'event_date', 'date', 'timestamp', 'last_updated', 'position_updated_at']),
          bearing: num(r.true_track ?? r.heading ?? r.course ?? r.cog) ?? 0,
          speedKt: num(r.speed_knots ?? r.sog) ?? 0,
          altitude: num(r.alt ?? r.altitude ?? r.altitude_ft),
          url: safeUrl(text(r, ['link', 'url', 'source_url', 'article_url'], firstOf(r, '_urls_list'))),
          flag: def.id === 'military_bases' ? flagCode(text(r, ['country'])) : '',
          mode: moved?.mode ?? 'reported',
          raw: compactRaw(r),
        },
      });
    });
  return { type: 'FeatureCollection', features };
}

/**
 * 航空器、船只的尾迹（数据中的 trail：[[lat,lng(,高度,时间秒)],...]，末尾接当前位置）。
 * 带时间的尾迹在跳点处断开（2026-12-29 实例：占位地址 000001 的尾迹从迪拜跳到釜山又跳回），口径同 {@link isJump}；
 * 当前位置没有时间，按取数时刻 now 判断。
 */
export function trails(payload: Payload, def: LayerDef, now = Date.now()): FeatureCollection<LineString, { layerId: string }> {
  const features: Feature<LineString, { layerId: string }>[] = [];
  if (!def.moving) return { type: 'FeatureCollection', features };
  const kind = def.group === 'maritime' ? 'VESSEL' : 'AIR';
  for (const r of records(payload, def).slice(0, 600)) {
    const trail = Array.isArray(r.trail) ? r.trail : [];
    const pts: { pos: [number, number]; ts: number | null }[] = [];
    for (const p of trail) {
      const pos = Array.isArray(p) && p.length >= 2 ? valid(num(p[1]), num(p[0])) : null;
      if (!pos) continue;
      const t = Array.isArray(p) && p.length >= 4 ? num(p[3]) : null;
      pts.push({ pos, ts: t != null && t > 1e9 ? t * 1000 : null });
    }
    const cur = coordinates(r);
    if (cur) pts.push({ pos: cur, ts: now });
    let seg: [number, number][] = [];
    const flush = () => {
      if (seg.length > 1) features.push({ type: 'Feature', geometry: { type: 'LineString', coordinates: seg }, properties: { layerId: def.id } });
      seg = [];
    };
    for (let i = 0; i < pts.length; i++) {
      const a = pts[i - 1];
      const b = pts[i];
      if (
        a &&
        a.ts != null &&
        b.ts != null &&
        isJump(
          { ts: new Date(a.ts).toISOString(), lat: a.pos[1], lng: a.pos[0] },
          { ts: new Date(b.ts).toISOString(), lat: b.pos[1], lng: b.pos[0] },
          kind,
        )
      ) {
        flush();
      }
      seg.push(b.pos);
    }
    flush();
  }
  return { type: 'FeatureCollection', features };
}
