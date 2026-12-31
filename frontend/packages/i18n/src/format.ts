/**
 * 格式化（《前端详细设计》4.2）：后端时间一律 UTC，按用户时区显示；数字默认西方数字（阿拉伯语界面也是）；
 * 识别码、坐标始终西方数字。
 */
import type { Names } from '@basira/api';

export interface FormatOptions {
  lang: string;
  timeZone?: string | null;
  numerals?: 'latn' | 'arab';
}

function locale(o: FormatOptions, forceLatin = false): string {
  const nu = forceLatin || o.numerals !== 'arab' || o.lang !== 'ar' ? 'latn' : 'arab';
  const base = o.lang === 'ar' ? 'ar' : o.lang;
  return `${base}-u-nu-${nu}${o.lang === 'ar' ? '-ca-gregory' : ''}`;
}

export function formatDateTime(iso: string | null | undefined, o: FormatOptions, withSeconds = false): string {
  if (!iso) return '';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return String(iso);
  return new Intl.DateTimeFormat(locale(o), {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: withSeconds ? '2-digit' : undefined,
    hourCycle: 'h23',
    timeZone: o.timeZone ?? undefined,
  }).format(d);
}

export function formatDate(iso: string | null | undefined, o: FormatOptions): string {
  if (!iso) return '';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return String(iso);
  return new Intl.DateTimeFormat(locale(o), {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    timeZone: o.timeZone ?? undefined,
  }).format(d);
}

export function formatNumber(n: number | null | undefined, o: FormatOptions, digits?: number): string {
  if (n === null || n === undefined || Number.isNaN(n)) return '';
  return new Intl.NumberFormat(locale(o), { maximumFractionDigits: digits ?? 2 }).format(n);
}

function dms(v: number, pos: string, neg: string): string {
  const a = Math.abs(v);
  const d = Math.floor(a);
  const mFloat = (a - d) * 60;
  const m = Math.floor(mFloat);
  const s = (mFloat - m) * 60;
  return `${d}°${String(m).padStart(2, '0')}′${s.toFixed(1).padStart(4, '0')}″${v >= 0 ? pos : neg}`;
}

/** 坐标：十进制度 5 位小数，或度分秒。始终西方数字。 */
export function formatCoord(lat: number, lng: number, mode: 'decimal' | 'dms' = 'decimal'): string {
  if (mode === 'dms') return `${dms(lat, 'N', 'S')} ${dms(lng, 'E', 'W')}`;
  return `${lat.toFixed(5)}, ${lng.toFixed(5)}`;
}

export function formatBytes(n: number): string {
  if (n < 1024) return `${n} B`;
  const units = ['KB', 'MB', 'GB', 'TB'];
  let v = n / 1024;
  let i = 0;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v.toFixed(v >= 100 ? 0 : 1)} ${units[i]}`;
}

/** 本体名称：当前语言 → 英语 → 中文 → 编码（4.2）。 */
export function nameOf(names: Names | undefined | null, lang: string, code: string): string {
  const key = (lang.startsWith('zh') ? 'zh' : lang) as keyof Names;
  return names?.[key] || names?.en || names?.zh || code;
}
