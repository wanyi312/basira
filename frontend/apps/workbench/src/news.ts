/** 媒体信源页的筛选逻辑（与页面分开，便于测试）。 */

export interface NewsSourceDisplay {
  outlet?: string;
  outlet_ar?: string;
  region?: string;
  region_ar?: string;
  category?: string;
  color?: string;
}

export interface NewsSource {
  id: string;
  name: string;
  type: string;
  status: string;
  enabled?: boolean;
  last_success_at?: string | null;
  data_until?: string | null;
  display?: NewsSourceDisplay;
}

export interface NewsFilter {
  outlet?: string;
  region?: string;
  category?: string;
}

/** 媒体名：管理台填写的 outlet，没有时用信源名称。同一媒体的多个订阅地址（如 BBC 国际、财经）合为一项。 */
export const outletKey = (s: NewsSource) => s.display?.outlet || s.name;

/** 只取新闻信源。 */
export const newsSources = (all: NewsSource[]) => all.filter((s) => s.type === 'news');

/** 满足筛选条件的信源 ID（排序后，作为查询键保持稳定）。 */
export function matchingSourceIds(sources: NewsSource[], f: NewsFilter): string[] {
  return sources
    .filter((s) => !f.outlet || outletKey(s) === f.outlet)
    .filter((s) => !f.region || s.display?.region === f.region)
    .filter((s) => !f.category || s.display?.category === f.category)
    .map((s) => s.id)
    .sort();
}

/** 启用但无法采集的信源（离线、降级），按媒体去重。 */
export function failingOutlets(sources: NewsSource[], label: (s: NewsSource) => string): string[] {
  const out: string[] = [];
  for (const s of sources) {
    if (s.enabled !== false && (s.status === 'OFFLINE' || s.status === 'DEGRADED') && !out.includes(label(s))) out.push(label(s));
  }
  return out;
}

export function uniq(values: (string | undefined | null)[]): string[] {
  return [...new Set(values.filter((v): v is string => !!v))].sort();
}

const OK = new Set(['ONLINE', 'DELAYED']);

/** 启用信源的健康统计：“延迟”只表示信源最近没有发新文章，采集本身正常。 */
export function sourceHealth(enabled: NewsSource[]): { total: number; ok: number; failing: number } {
  const ok = enabled.filter((s) => OK.has(s.status)).length;
  const failing = enabled.filter((s) => s.status === 'OFFLINE' || s.status === 'DEGRADED').length;
  return { total: enabled.length, ok, failing };
}

/**
 * 今日、近 1 小时的新文章数。数据是按时间倒序的最新一页；当这一页全部落在时间窗内且还有更多时，
 * 只能说“至少这么多”，显示为 “N+”。
 */
export function newsCounts(latest: { captured_at: string }[], hasMore: boolean, now: Date): { today: string; lastHour: string } {
  const start = new Date(now);
  start.setHours(0, 0, 0, 0);
  const count = (since: number) => {
    const n = latest.filter((a) => Date.parse(a.captured_at) >= since).length;
    return hasMore && n === latest.length && n > 0 ? `${n}+` : String(n);
  };
  return { today: count(start.getTime()), lastHour: count(now.getTime() - 3_600_000) };
}
