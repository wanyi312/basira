/** 融合研判工作台（doc/融合研判工作台与AI研判摘要设计.md 第 3 章）：类型和不依赖界面的处理。 */
import type { Entity, Relation } from '@basira/api';
import type { CopilotRef } from './copilot';

export type ObjectType = 'entity' | 'relation';

export interface PinnedRef {
  type: ObjectType;
  id: string;
  version?: number | null;
}

export interface ScopeFilters {
  tier?: 'CANDIDATE' | 'TRUSTED';
  relation_types?: string[];
  from?: string;
  to?: string;
}

/** 范围内的航迹（设计 11.1）：船舶为 MMSI，飞机为小写的 ICAO24。 */
export interface TrackRef {
  track_key: string;
  kind: 'AIR' | 'VESSEL';
  label?: string | null;
  entity_id?: string | null;
  /** 与实体的对应：strong 为识别码（MMSI、ICAO24，占位地址要地址加呼号）；weak 只有呼号相同。 */
  entity_link?: 'strong' | 'weak' | null;
  /** scope：会话直接带入；entity：范围内平台实体对应的；corroboration：范围内关系的印证计入的（带关系和航迹段）。 */
  source?: 'scope' | 'entity' | 'corroboration';
  relation_id?: string | null;
  segment?: TimeWindow | null;
}

/** 印证引用的航迹（doc/航迹参与交叉印证设计.md 4.4）：counted 为计入印证，否则是只有一个锚点的弱关联候选。 */
export interface CorroborationTrack {
  track_key: string;
  track_kind: 'AIR' | 'VESSEL';
  callsign?: string | null;
  counted: boolean;
  anchors: string[];
  closest_km?: number | null;
  closest_at?: string | null;
  features: string[];
  methods: string[];
  segment_from: string;
  segment_to: string;
  note?: string | null;
}

export interface TimeWindow {
  from: string;
  to: string;
}

export interface FusionSession {
  id: string;
  owner_id: string;
  title: string;
  scope: {
    seed_entity_ids: string[];
    seed_relation_ids: string[];
    asset_ids: string[];
    depth: number;
    filters: ScopeFilters;
    tracks?: TrackRef[];
    window?: TimeWindow;
  };
  pinned: PinnedRef[];
  notes?: string;
  assessment_ids: string[];
  status: 'OPEN' | 'ARCHIVED';
  version: number;
  created_at: string;
  updated_at: string;
  editable: boolean;
}

export interface EvidenceItem {
  id: string;
  source_family: 'osint' | 'sigint' | 'air_picture' | string;
  captured_at: string;
  snippet?: string | null;
  snippet_verified?: boolean | null;
  translation?: string | null;
  asset_id: string;
  segment_id?: string | null;
  asset_title?: string | null;
  classification?: string | null;
  source_type?: string | null;
}

export interface Corroboration {
  relation_id: string;
  strength: 'weak' | 'mid' | 'strong';
  weighted_score: number;
  dimensions: Record<string, { score?: number; note?: string } | undefined>;
  missing: string[];
  suggested_credibility?: string | null;
  tracks?: CorroborationTrack[];
}

export interface ScopeChange {
  type: ObjectType;
  id: string;
  from_version?: number | null;
  to_version?: number | null;
  state?: string | null;
}

export interface ScopeResult {
  nodes: Entity[];
  edges: Relation[];
  truncated?: boolean;
  evidence: Record<string, { total: number; items: EvidenceItem[] } | undefined>;
  corroborations: Record<string, Corroboration | undefined>;
  changes: ScopeChange[];
  tracks?: TrackRef[];
}

export interface KeyJudgment {
  text: string;
  likelihood: string | null;
  citations: string[];
}

export interface BriefSections {
  bluf: string;
  key_judgments: KeyJudgment[];
  evidence: string;
  counter: string;
  alternatives: string;
  gaps: { text: string; suggestion: string | null }[];
}

export interface BriefResult {
  turn_id?: string;
  status: 'OK' | 'NO_SOURCES' | string;
  mode?: 'brief' | 'followup';
  answer: string;
  sections?: BriefSections;
  citations: CopilotRef[];
  unsupported?: boolean;
  omitted?: { entities: number; relations: number; tracks?: number };
  warnings?: string[];
}

export interface BriefRecord {
  id: string;
  account_id: string;
  mode: 'brief' | 'followup';
  question?: string | null;
  status: string;
  result: BriefResult;
  object_count: number;
  scope_version: number;
  at: string;
}

export interface SimilarAssessment {
  id: string;
  title: string;
  state: string;
  overlap: number;
  statement?: string;
}

export const FAMILIES = ['osint', 'sigint', 'air_picture'] as const;
export const STRENGTH_ORDER: Record<string, number> = { strong: 0, mid: 1, weak: 2 };

/**
 * 从其他页面打开工作台的链接（新建会话）：实体、关系或素材 ID，航迹（每条一个 track 参数：类型~航迹键~名称），时间窗。
 */
export function newSessionLink(seed: {
  entity?: string[];
  relation?: string[];
  asset?: string[];
  track?: { kind: 'AIR' | 'VESSEL'; key: string; label?: string | null }[];
  window?: TimeWindow | null;
  title?: string | null;
}): string {
  const q = new URLSearchParams();
  if (seed.entity?.length) q.set('entity', seed.entity.join(','));
  if (seed.relation?.length) q.set('relation', seed.relation.join(','));
  if (seed.asset?.length) q.set('asset', seed.asset.join(','));
  for (const tr of seed.track ?? []) q.append('track', [tr.kind, tr.key, tr.label ?? ''].join('~'));
  if (seed.window) {
    q.set('from', seed.window.from);
    q.set('to', seed.window.to);
  }
  if (seed.title) q.set('title', seed.title.slice(0, 200));
  return `/fusion/new?${q.toString()}`;
}

const MAX_WINDOW_MS = 72 * 3600_000;

/** 新建链接中的种子（只接受合法的 ID 和航迹键，各自截到上限；时间窗不合法时忽略）。 */
export function seedFromParams(p: URLSearchParams): {
  entity_ids: string[];
  relation_ids: string[];
  asset_ids: string[];
  tracks: TrackRef[];
  window?: TimeWindow;
} {
  const ids = (k: string, max: number) =>
    (p.get(k) ?? '')
      .split(',')
      .map((x) => x.trim())
      .filter((x) => /^[A-Za-z0-9_-]{1,40}$/.test(x))
      .slice(0, max);
  const tracks: TrackRef[] = [];
  for (const v of p.getAll('track')) {
    const [kind, key, ...rest] = v.split('~');
    if ((kind === 'AIR' || kind === 'VESSEL') && /^[A-Za-z0-9]{1,32}$/.test(key ?? '') && tracks.length < 20) {
      const label = rest.join('~').trim().slice(0, 100);
      tracks.push({ kind, track_key: kind === 'AIR' ? key.toLowerCase() : key, label: label || null });
    }
  }
  const from = Date.parse(p.get('from') ?? '');
  const to = Date.parse(p.get('to') ?? '');
  const window = Number.isFinite(from) && Number.isFinite(to) && to > from && to - from <= MAX_WINDOW_MS
    ? { from: new Date(from).toISOString(), to: new Date(to).toISOString() }
    : undefined;
  return { entity_ids: ids('entity', 50), relation_ids: ids('relation', 60), asset_ids: ids('asset', 20), tracks, ...(window ? { window } : {}) };
}

/** 告警进入时的时间窗：首次命中前 1 小时到最后命中后 1 小时，最长 72 小时（截掉较早的部分）。 */
export function alertWindow(firstHit: string, lastHit: string): TimeWindow | null {
  const a = Date.parse(firstHit);
  const b = Date.parse(lastHit);
  if (!Number.isFinite(a) || !Number.isFinite(b)) return null;
  const to = b + 3600_000;
  const from = Math.max(a - 3600_000, to - MAX_WINDOW_MS);
  return { from: new Date(from).toISOString(), to: new Date(to).toISOString() };
}

/**
 * 地图的时间窗（11.1）：会话设定的优先；否则时间轴上选中的那一天（本地日期）；都没有时为最近 24 小时。
 */
export function mapWindow(scopeWindow: TimeWindow | undefined, day: string | null, now: number): TimeWindow {
  if (scopeWindow) return scopeWindow;
  if (day) {
    const start = new Date(`${day}T00:00:00`).getTime();
    return { from: new Date(start).toISOString(), to: new Date(start + 24 * 3600_000).toISOString() };
  }
  return { from: new Date(now - 24 * 3600_000).toISOString(), to: new Date(now).toISOString() };
}

/** 按 24 小时分段（数据服务每次最多查 24 小时）。 */
export function windowChunks(w: TimeWindow): TimeWindow[] {
  const out: TimeWindow[] = [];
  const end = Date.parse(w.to);
  for (let a = Date.parse(w.from); a < end; a += 24 * 3600_000) {
    out.push({ from: new Date(a).toISOString(), to: new Date(Math.min(end, a + 24 * 3600_000)).toISOString() });
  }
  return out;
}

export interface TrackPoint {
  ts: string;
  lat: number;
  lng: number;
  altitude_ft?: number | null;
  speed_kt?: number | null;
  callsign?: string | null;
}

function km(a: { lat: number; lng: number }, b: { lat: number; lng: number }): number {
  const rad = Math.PI / 180;
  const dLat = (b.lat - a.lat) * rad;
  const dLng = (b.lng - a.lng) * rad;
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(a.lat * rad) * Math.cos(b.lat * rad) * Math.sin(dLng / 2) ** 2;
  return 2 * 6371 * Math.asin(Math.min(1, Math.sqrt(h)));
}

/**
 * 跳点：与上一个点距离至少 5 公里、推算地速超过 1500 节（船舶 100 节）。多半是共用地址的另一架飞机或坏点，
 * 与业务服务航迹规则、航迹摘要同口径；地图在跳点处断开，不画横跨的直线。
 */
export function isJump(a: { ts: string; lat: number; lng: number }, b: { ts: string; lat: number; lng: number }, kind?: string): boolean {
  const d = km(a, b);
  if (d < 5) return false;
  const hours = Math.max(Math.abs(Date.parse(b.ts) - Date.parse(a.ts)), 1000) / 3_600_000;
  return d / 1.852 / hours > (kind === 'VESSEL' ? 100 : 1500);
}

/** 按跳点把航迹点切成几段线（每段为 [经度, 纬度] 序列）；坐标无效的点跳过。 */
export function splitAtJumps(points: { ts: string; lat: number; lng: number }[], kind?: string): [number, number][][] {
  const out: [number, number][][] = [];
  let prev: { ts: string; lat: number; lng: number } | null = null;
  for (const p of points) {
    if (!Number.isFinite(p.lat) || !Number.isFinite(p.lng)) continue;
    if (!prev || isJump(prev, p, kind)) out.push([]);
    out[out.length - 1].push([p.lng, p.lat]);
    prev = p;
  }
  return out;
}

/** 航迹截到某一时刻：画到该时刻的线（在跳点处断成几段），和该时刻的最新位置（时刻之前没有点时为 null）。 */
export function clipTrack(
  points: TrackPoint[],
  at: number,
  kind?: string,
): { line: [number, number][]; segments: [number, number][][]; head: TrackPoint | null } {
  const shown: TrackPoint[] = [];
  let head: TrackPoint | null = null;
  for (const p of points) {
    if (Date.parse(p.ts) > at) break;
    if (!Number.isFinite(p.lat) || !Number.isFinite(p.lng)) continue;
    shown.push(p);
    head = p;
  }
  return { line: shown.map((p) => [p.lng, p.lat]), segments: splitAtJumps(shown, kind), head };
}

/** 详情页签的航迹统计（与业务服务给 AI 的摘要同口径）。 */
export function trackStats(points: TrackPoint[]): {
  points: number;
  first?: TrackPoint;
  last?: TrackPoint;
  altMax: number | null;
  speedMax: number | null;
  callsigns: string[];
} {
  let altMax: number | null = null;
  let speedMax: number | null = null;
  const callsigns: string[] = [];
  for (const p of points) {
    if (p.altitude_ft != null) altMax = altMax == null ? p.altitude_ft : Math.max(altMax, p.altitude_ft);
    if (p.speed_kt != null) speedMax = speedMax == null ? p.speed_kt : Math.max(speedMax, p.speed_kt);
    const c = p.callsign?.trim();
    if (c && !callsigns.includes(c) && callsigns.length < 5) callsigns.push(c);
  }
  return { points: points.length, first: points[0], last: points[points.length - 1], altMax, speedMax, callsigns };
}

/** 航迹配色（与信源族、严重程度的颜色区分开）。 */
export const TRACK_COLORS = ['#13c2c2', '#eb2f96', '#faad14', '#722ed1', '#a0d911', '#2f54eb', '#fa541c', '#08979c'];

/** ICD 203 七级可能性（决策 4 方案 A 的默认值），结论中存编码。顺序与 AI 研判的词表一致。 */
export const LIKELIHOOD_CODES = ['almost_certain', 'very_likely', 'likely', 'roughly_even', 'unlikely', 'very_unlikely', 'almost_no_chance'] as const;
export type LikelihoodCode = (typeof LIKELIHOOD_CODES)[number];
const LIKELIHOOD_TERMS: string[][] = [
  ['几乎肯定', '很可能', '可能', '大致相当', '不太可能', '很不可能', '几乎不可能'],
  ['almost certainly', 'very likely', 'likely', 'roughly even chance', 'unlikely', 'very unlikely', 'almost no chance'],
  ['شبه مؤكد', 'مرجح جدًا', 'مرجح', 'احتمال متساوٍ تقريبًا', 'غير مرجح', 'غير مرجح جدًا', 'شبه مستحيل'],
];
export const CONFIDENCE_CODES = ['high', 'medium', 'low'] as const;

/** AI 研判给出的可能性用语 → 编码；不在词表中时为 undefined。 */
export function likelihoodCode(term: string | null | undefined): LikelihoodCode | undefined {
  if (!term) return undefined;
  const t = term.trim().toLowerCase();
  for (const list of LIKELIHOOD_TERMS) {
    const i = list.findIndex((x) => x.toLowerCase() === t);
    if (i >= 0) return LIKELIHOOD_CODES[i];
  }
  return undefined;
}

/**
 * 写成结论时按 AI 研判预填结构化字段（11.2）：可能性取第一条关键判断的用语；备选假设取“替代解释”的每一条；
 * 情报缺口取“情报缺口”的每一条。引用 [S#] 都去掉。置信度不预填。
 */
export function prefillStructured(s: BriefSections | undefined): {
  likelihood?: LikelihoodCode;
  alternatives: string[];
  gaps: { gap: string; suggestion: string }[];
} {
  const strip = (x: string) => x.replace(/\s*\[S\d{1,3}\]/g, '').trim();
  if (!s) return { alternatives: [], gaps: [] };
  const alternatives = s.alternatives
    .split('\n')
    .map((l) => strip(l.replace(/^\s*(?:[-*•]|\d+[.)、])\s*/, '')))
    .filter(Boolean)
    .slice(0, 10)
    .map((x) => x.slice(0, 1000));
  const gaps = s.gaps
    .map((g) => ({ gap: strip(g.text).slice(0, 1000), suggestion: strip(g.suggestion ?? '').slice(0, 1000) }))
    .filter((g) => g.gap)
    .slice(0, 20);
  return { likelihood: likelihoodCode(s.key_judgments[0]?.likelihood), alternatives, gaps };
}

/** 时间轴：按天统计范围内关系证据的采集时间，按信源族分开。 */
export function timeline(evidence: ScopeResult['evidence']): { day: string; counts: Record<string, number>; total: number }[] {
  const days = new Map<string, Record<string, number>>();
  for (const v of Object.values(evidence)) {
    for (const e of v?.items ?? []) {
      const day = e.captured_at.slice(0, 10);
      const c = days.get(day) ?? {};
      c[e.source_family] = (c[e.source_family] ?? 0) + 1;
      days.set(day, c);
    }
  }
  return [...days.entries()]
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([day, counts]) => ({ day, counts, total: Object.values(counts).reduce((a, b) => a + b, 0) }));
}

/** 某天有证据的关系。 */
export function relationsOnDay(evidence: ScopeResult['evidence'], day: string): Set<string> {
  const out = new Set<string>();
  for (const [id, v] of Object.entries(evidence)) {
    if (v?.items.some((e) => e.captured_at.startsWith(day))) out.add(id);
  }
  return out;
}

/** 印证页签：关系按强度（strong → mid → weak → 没有记录）、再按得分排序。 */
export function byStrength(edges: Relation[], corr: ScopeResult['corroborations']): Relation[] {
  const rank = (e: Relation) => STRENGTH_ORDER[corr[e.id]?.strength ?? e.corroboration_strength ?? ''] ?? 3;
  return [...edges].sort((a, b) => rank(a) - rank(b) || (corr[b.id]?.weighted_score ?? 0) - (corr[a.id]?.weighted_score ?? 0));
}

/** 写成结论的依据：有钉选时用钉选的对象，否则用 AI 引用到的实体和关系（3.3 第 4 条）。 */
export function basisFor(pinned: PinnedRef[], citations: CopilotRef[], versions: Map<string, number>): PinnedRef[] {
  if (pinned.length) return pinned.map((p) => ({ ...p, version: versions.get(p.id) ?? p.version ?? null }));
  const seen = new Set<string>();
  const out: PinnedRef[] = [];
  for (const c of citations) {
    if ((c.type === 'entity' || c.type === 'relation') && c.object_id && !seen.has(c.object_id)) {
      seen.add(c.object_id);
      out.push({ type: c.type, id: c.object_id, version: versions.get(c.object_id) ?? null });
    }
  }
  return out;
}

/** 结论陈述的预填：BLUF 和关键判断，去掉 [S#]，前面加可删除的“AI 起草”标记。 */
export function prefillStatement(s: BriefSections | undefined, answer: string, marker: string): string {
  const strip = (x: string) => x.replace(/\s*\[S\d{1,3}\]/g, '').trim();
  const body = s
    ? [strip(s.bluf), ...s.key_judgments.map((k) => `- ${strip(k.text)}`)].filter(Boolean).join('\n')
    : strip(answer);
  return `${marker}\n${body}`;
}

/** 钉选的切换。 */
export function togglePin(pinned: PinnedRef[], ref: PinnedRef): PinnedRef[] {
  return pinned.some((p) => p.type === ref.type && p.id === ref.id)
    ? pinned.filter((p) => !(p.type === ref.type && p.id === ref.id))
    : [...pinned, ref];
}

/** 一个关键判断是否需要标黄：没有引用，或可能性用语不在词表中。 */
export function judgmentWarnings(k: KeyJudgment): ('noCitation' | 'unknownLikelihood')[] {
  const out: ('noCitation' | 'unknownLikelihood')[] = [];
  if (k.citations.length === 0) out.push('noCitation');
  if (!k.likelihood) out.push('unknownLikelihood');
  return out;
}
