/** 文档情报中心、音频分析台共用的数据类型和纯函数（与页面分开，便于测试）。 */

export type AnalysisKind = 'document' | 'audio';

/** 数据服务 GET /assets 的一行。 */
export interface AssetRow {
  id: string;
  org_id: string;
  title: string | null;
  language: string | null;
  captured_at: string;
  ingested_at?: string | null;
  status: string;
  status_reason?: string | null;
  mime_type?: string | null;
  size_bytes?: number | null;
  duration_ms?: number | null;
  classification?: string | null;
  description?: string | null;
}

export interface AssetPage {
  items: AssetRow[];
  has_more: boolean;
  next_before: string | null;
}

export interface Segment {
  id: string;
  seq: number;
  start_ms?: number | null;
  end_ms?: number | null;
  speaker_label?: string | null;
  text: string;
  language?: string | null;
  translation?: string | null;
  translation_lang?: string | null;
  /** 多语言译文 {语言: 译文}，按界面语言选用。 */
  translations?: Record<string, string> | null;
  confidence?: number | null;
  /** 文字来源：text 正文或文字层，ocr 扫描页识别，ocr_image 图片中的文字（文档插图、新闻配图）。 */
  origin?: 'text' | 'ocr' | 'ocr_image' | null;
  page?: number | null;
  model_name?: string;
  model_version?: string;
}

export interface Mention {
  id: string;
  segment_id?: string;
  text: string;
  entity_type: string;
  char_start?: number;
  char_end?: number;
  confidence?: number;
}

/** 数据服务 GET /assets/{id}/graph。 */
export interface GraphEntity {
  id: string;
  org_id: string;
  type: string;
  label: string;
  aliases?: string[];
  tier: 'CANDIDATE' | 'TRUSTED';
  state: string;
  version: number;
  machine_confidence?: number | null;
  public_entity_id?: string | null;
}

export interface GraphRelation {
  id: string;
  org_id: string;
  type: string;
  source_entity_id: string;
  target_entity_id: string;
  tier: 'CANDIDATE' | 'TRUSTED';
  state: string;
  version: number;
  machine_confidence?: number | null;
  corroboration_strength?: string | null;
  /** 有效时间（有时效的关系类型，如隶属、指挥、驻地；评审 Z48） */
  valid_from?: string | null;
  valid_to?: string | null;
  snippet?: string | null;
  /** 片段是否逐字出自原文（评审 Z38）；为空表示不适用 */
  snippet_verified?: boolean | null;
  segment_id?: string | null;
}

export interface AssetGraph {
  entities: GraphEntity[];
  relations: GraphRelation[];
}

export interface Excerpt {
  id: string;
  asset_id: string;
  segment_id?: string | null;
  start_ms?: number | null;
  end_ms?: number | null;
  text: string;
  note?: string | null;
  created_by: string;
  created_at: string;
}

/** 处理中的状态：列表需要定时刷新。 */
export const IN_PROGRESS = ['STORED', 'PROCESSING'];

/** 素材状态 → 页面上的处理阶段。 */
export function phaseOf(status: string): 'queued' | 'processing' | 'done' | 'failed' | 'archived' {
  switch (status) {
    case 'STORED':
      return 'queued';
    case 'PROCESSING':
      return 'processing';
    case 'PROCESSED':
      return 'done';
    case 'FAILED':
      return 'failed';
    default:
      return 'archived';
  }
}

/** 文件格式简称（PDF、DOCX、TXT、MP3…），取自 MIME 类型。 */
export function formatOf(mime?: string | null): string {
  if (!mime) return '';
  const map: Record<string, string> = {
    'application/pdf': 'PDF',
    'application/vnd.openxmlformats-officedocument.wordprocessingml.document': 'DOCX',
    'text/plain': 'TXT',
    'audio/wav': 'WAV',
    'audio/mpeg': 'MP3',
    'audio/mp4': 'M4A',
    'audio/flac': 'FLAC',
    'audio/ogg': 'OGG',
    'audio/amr': 'AMR',
  };
  return map[mime] ?? mime.split('/').pop()!.toUpperCase();
}

/** 上传时可选的源语种（ISO 639）。界面上的名称用 Intl.DisplayNames 按界面语言显示。 */
export const SOURCE_LANGUAGES = ['ar', 'fa', 'ur', 'ru', 'en', 'zh', 'he', 'tr', 'fr'];

/** 转写引擎支持的语种（2026-12-26 在验证服务器实测）。音频必须指定其中之一：引擎不会识别语种，对不认识的语种会转写出乱码。 */
export const AUDIO_LANGUAGES = ['ar', 'fa', 'ur', 'ru', 'en', 'zh'];

const AUDIO_EXT = /\.(wav|mp3|m4a|flac|ogg|oga|opus|amr|aac|wma)$/i;

/** 按文件名判断是否为音频（上传表单据此要求选择语种）。 */
export function isAudioFile(name: string): boolean {
  return AUDIO_EXT.test(name);
}

export function languageName(code: string | null | undefined, uiLang: string): string {
  if (!code) return '';
  try {
    return new Intl.DisplayNames([uiLang], { type: 'language' }).of(code) ?? code;
  } catch {
    return code;
  }
}

/** 摘要、翻译的输入：按段落顺序拼接原文，不超过 max 个字符（模型服务的上限）。 */
export function joinedText(segments: Segment[], max = 20000): string {
  let out = '';
  for (const s of [...segments].sort((a, b) => a.seq - b.seq)) {
    const t = s.text.trim();
    if (!t) continue;
    const next = out ? `${out}\n${t}` : t;
    if (next.length > max) return out || t.slice(0, max);
    out = next;
  }
  return out;
}

/** 当前播放时间所在的转写段。 */
export function segmentAt(segments: Segment[], ms: number): Segment | undefined {
  return segments.find((s) => s.start_ms != null && s.end_ms != null && ms >= s.start_ms && ms < s.end_ms);
}

export interface Lane {
  speaker: string;
  spans: { start: number; end: number; segmentId: string }[];
}

/** 说话人时间轨：每个说话人一条轨道，按首次出现排序；没有说话人标签的段归入空标签。 */
export function speakerLanes(segments: Segment[]): Lane[] {
  const lanes = new Map<string, Lane>();
  for (const s of [...segments].sort((a, b) => (a.start_ms ?? 0) - (b.start_ms ?? 0))) {
    if (s.start_ms == null || s.end_ms == null || s.end_ms <= s.start_ms) continue;
    const key = s.speaker_label ?? '';
    if (!lanes.has(key)) lanes.set(key, { speaker: key, spans: [] });
    lanes.get(key)!.spans.push({ start: s.start_ms, end: s.end_ms, segmentId: s.id });
  }
  return [...lanes.values()];
}

/** 说话人的颜色（同一标签总是同一颜色）。 */
const SPEAKER_COLORS = ['#4e9c74', '#4a72ad', '#b0822f', '#9a5fb5', '#3fa3a3', '#b8504f', '#7a8c3a', '#c06d9a'];
export function speakerColor(label: string, all: string[]): string {
  const i = all.indexOf(label);
  return SPEAKER_COLORS[(i < 0 ? 0 : i) % SPEAKER_COLORS.length];
}

/** 波形：把 PCM 采样压缩成 n 个峰值（0~1）。 */
export function peaks(samples: Float32Array, n: number): number[] {
  if (n <= 0 || samples.length === 0) return [];
  const size = Math.max(1, Math.floor(samples.length / n));
  const out: number[] = [];
  let max = 0;
  for (let i = 0; i < n; i++) {
    let p = 0;
    const end = Math.min(samples.length, (i + 1) * size);
    for (let j = i * size; j < end; j++) {
      const v = Math.abs(samples[j]);
      if (v > p) p = v;
    }
    out.push(p);
    if (p > max) max = p;
  }
  return max > 0 ? out.map((p) => p / max) : out;
}

/**
 * 原文中选中的文字 → 证据摘录。选区必须落在同一个转写段内（段落元素带 data-seg 属性）；
 * 返回 null 表示选区为空、跨段或不在原文区域。
 */
export function excerptFromSelection(
  text: string,
  segId: string | null | undefined,
  segments: Segment[],
): { text: string; segment_id: string; start_ms?: number; end_ms?: number } | null {
  const t = text.replace(/\s+/g, ' ').trim();
  if (!t || !segId) return null;
  const s = segments.find((x) => x.id === segId);
  if (!s) return null;
  return {
    text: t.slice(0, 4000),
    segment_id: s.id,
    ...(s.start_ms != null ? { start_ms: s.start_ms } : {}),
    ...(s.end_ms != null ? { end_ms: s.end_ms } : {}),
  };
}

/** 本文档的实体：按类型分组，组内按名称排序；被驳回的排在最后。 */
export function groupEntities(entities: GraphEntity[]): [string, GraphEntity[]][] {
  const groups = new Map<string, GraphEntity[]>();
  for (const e of entities) groups.set(e.type, [...(groups.get(e.type) ?? []), e]);
  for (const list of groups.values()) {
    list.sort((a, b) => Number(a.state === 'denied') - Number(b.state === 'denied') || a.label.localeCompare(b.label));
  }
  return [...groups.entries()].sort((a, b) => b[1].length - a[1].length || a[0].localeCompare(b[0]));
}

/** 关系当前可执行的研判动作。公共图谱的对象只能看。 */
export function relationActions(r: GraphRelation, myOrg: string): { verify: boolean; deny: boolean; restore: boolean } {
  const own = r.org_id === myOrg;
  const inactive = ['denied', 'expired', 'revoked'].includes(r.state);
  return {
    verify: own && r.tier === 'CANDIDATE' && !inactive,
    deny: own && r.tier === 'CANDIDATE' && !inactive,
    restore: own && r.state === 'denied',
  };
}

/** 实体当前可执行的研判动作（驳回 / 恢复）。可信实体的修改要审批，这里不提供。 */
export function entityActions(e: GraphEntity, myOrg: string): { deny: boolean; restore: boolean } {
  const own = e.org_id === myOrg && e.tier === 'CANDIDATE';
  return { deny: own && e.state !== 'denied', restore: own && e.state === 'denied' };
}

export function timecode(ms?: number | null): string {
  if (ms == null) return '';
  const s = Math.floor(ms / 1000);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const sec = s % 60;
  return `${h > 0 ? `${h}:` : ''}${String(m).padStart(2, '0')}:${String(sec).padStart(2, '0')}`;
}

/** 素材处理失败、上传未通过校验的原因（错误码）对应的说明键；不认识的错误码用 other 并带上原码。 */
const KNOWN_REASONS = new Set([
  'TYPE_MISMATCH', 'TOO_LARGE', 'DAMAGED', 'TOO_LONG', 'VIRUS', 'NOT_UPLOADED', 'EXPIRED', 'upload_expired', 'duplicate',
  'NO_TEXT', 'ENCRYPTED_DOCUMENT', 'CORRUPT_DOCUMENT', 'UNSUPPORTED_FORMAT', 'CONTENT_TOO_LARGE', 'DATA_REJECTED',
  'ASSET_GONE', 'processing_failed',
]);

export function reasonKey(code: string): { key: string; code: string } {
  return { key: KNOWN_REASONS.has(code) ? `analysis.reasons.${code}` : 'analysis.reasons.other', code };
}
