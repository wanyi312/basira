/** 导航精度降级图层（gpsjam 每日数据，数据/知识服务 gnss_degradation）。 */
export interface GeoCell {
  h3: string;
  org_id: string;
  metrics: { good?: number; bad?: number; degraded_ratio?: number | null };
  lat?: number | null;
  lng?: number | null;
  boundary?: number[][];
}

export interface GeoLayerDay {
  day: string;
  cells: number;
  flagged: number;
  updated_at: string;
}

export interface GeoLayerResult {
  layer: string;
  day: string;
  geometry: boolean;
  cells: GeoCell[];
  truncated: boolean;
}

/** 降级比例分档（gpsjam 的常用阈值：低于 2% 正常，2%–10% 中等，10% 以上较高）。样本不足时为 null。 */
export function level(ratio: number | null | undefined): 'none' | 'low' | 'medium' | 'high' {
  if (ratio === null || ratio === undefined) return 'none';
  if (ratio >= 0.1) return 'high';
  if (ratio >= 0.02) return 'medium';
  return 'low';
}

/** 地图上画格子：只画有边界、且降级比例达到中等以上的，最多 2000 个（避免浏览器卡顿）。 */
export function mapAreas(cells: GeoCell[], max = 2000): { polygon: number[][] }[] {
  return cells
    .filter((c) => c.boundary && c.boundary.length >= 4 && level(c.metrics.degraded_ratio) !== 'low' && level(c.metrics.degraded_ratio) !== 'none')
    .slice(0, max)
    .map((c) => ({ polygon: c.boundary as number[][] }));
}
