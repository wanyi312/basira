import type { CorrelationGroup } from './components/Correlations';

/** 跨平台同发现（doc/跨平台同发现设计.md）。 */
export interface Platform {
  /** 信源 ID；没有信源时为来源类型 */
  key: string;
  source_id: string | null;
  source_type: string;
  first_at: string;
  first_asset_id: string;
  count: number;
}

export interface SameEventReport {
  id: string;
  title: string | null;
  source_type: string;
  source_id: string | null;
  captured_at: string;
  score: number;
  shared_entities: string[];
}

export interface SameEvent {
  asset_id: string;
  hours: number;
  platform_count: number;
  platforms: Platform[];
  reports: SameEventReport[];
  report_count: number;
}

export type EventGroup = CorrelationGroup & { platform_count: number; platforms: Platform[] };

/** 面板的时间范围（小时）。 */
export const EVENT_HOURS = 24;

/** 由 2 个及以上平台报道的事件：平台多的在前，同样多的最近开始的在前。 */
export function crossPlatformEvents(groups: EventGroup[]): EventGroup[] {
  const start = (g: EventGroup) => g.platforms[0]?.first_at ?? '';
  return groups
    .filter((g) => g.platform_count >= 2)
    .sort((a, b) => b.platform_count - a.platform_count || start(b).localeCompare(start(a)) || a.id.localeCompare(b.id));
}

/** 事件的首篇报道（最早的一条）。 */
export function firstReport(g: EventGroup) {
  return [...g.assets].sort((a, b) => a.captured_at.localeCompare(b.captured_at) || a.id.localeCompare(b.id))[0];
}

/** 事实检测（doc/事实检测设计.md）。 */
export interface FactSourceRef {
  ref: string;
  asset_id: string;
  title: string | null;
  source_id: string | null;
  source_type: string;
  captured_at: string;
  same_platform: boolean;
}

export type ClaimStatus = 'corroborated' | 'unverified' | 'disputed' | 'contradicted';

export interface FactCheck {
  id?: string;
  asset_id: string;
  verdict: 'high' | 'medium' | 'low' | 'unverified';
  reason?: 'no_reports';
  score: number | null;
  platform_count: number;
  hours?: number;
  claims: { claim: string; status: ClaimStatus; score: number; platforms: number; supported_by: FactSourceRef[]; contradicted_by: FactSourceRef[]; note: string | null }[];
  sources: FactSourceRef[];
  checked_at?: string;
  checked_by?: string;
  model?: string;
}

/** 可信度标签的颜色。 */
export function verdictColor(v: FactCheck['verdict']): string {
  return v === 'high' ? 'success' : v === 'medium' ? 'warning' : v === 'low' ? 'error' : 'default';
}

export function claimColor(s: ClaimStatus): string {
  return s === 'corroborated' ? 'success' : s === 'disputed' ? 'warning' : s === 'contradicted' ? 'error' : 'default';
}
