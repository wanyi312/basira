/** 说话人和声纹库（模型引擎第 6 章；数据/知识服务 /assets/{id}/speakers）。 */
export interface VoiceCandidate {
  voiceprint_id: string;
  entity_id: string | null;
  label: string | null;
  score: number;
}

/** 分析员对说话人身份的确认。current 为 false：重新处理后该说话人的候选里已没有这个实体，需要复核，不替换标签。 */
export interface SpeakerIdentity {
  id: string;
  entity_id: string;
  entity_label: string;
  voiceprint_id?: string | null;
  score?: number | null;
  reason: string;
  confirmed_by: string;
  confirmed_at: string;
  current: boolean;
}

export interface Speaker {
  id: string;
  label: string;
  total_ms: number | null;
  segment_count: number;
  candidates: VoiceCandidate[];
  identity?: SpeakerIdentity | null;
}

/** 说话人标签 → 显示名：已确认（且仍有效）的显示实体名称，其余显示原标签。 */
export function speakerNames(speakers: readonly Speaker[] | undefined): Map<string, string> {
  const out = new Map<string, string>();
  (speakers ?? []).forEach((s) => {
    if (s.identity?.current) out.set(s.label, s.identity.entity_label);
  });
  return out;
}

/** 从本条录音的某个说话人登记的有效声纹。 */
export function enrolledFrom(voiceprints: readonly Voiceprint[] | undefined, assetId: string, label: string): Voiceprint[] {
  return (voiceprints ?? []).filter(
    (v) => v.status === 'ACTIVE' && v.sample?.asset_id === assetId && v.sample?.speaker_label === label,
  );
}

export interface Voiceprint {
  id: string;
  entity_id: string;
  label: string;
  engine: string;
  duration_ms: number;
  status: 'ACTIVE' | 'REVOKED';
  sample: { asset_id: string; speaker_label?: string | null; segments: { start_ms: number; end_ms: number }[] };
  enrolled_by: string;
  enrolled_at: string;
  revoked_at?: string | null;
  revoke_reason?: string | null;
  version: number;
}

/** 毫秒 → "m:ss"。 */
export function duration(ms: number | null | undefined): string {
  if (ms == null) return '—';
  const s = Math.round(ms / 1000);
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
}

/** 登记需要至少 5 秒语音（与 model.voiceprint.min-enroll-ms 默认值一致；服务端为准）。 */
export const MIN_ENROLL_MS = 5000;

export function canEnroll(s: Speaker): boolean {
  return (s.total_ms ?? 0) >= MIN_ENROLL_MS;
}

/** 说话人标签的颜色：S1、S2…按编号取固定的颜色（转写和说话人表格一致）；其他标签按名称散列。 */
const SPEAKER_COLORS = ['blue', 'green', 'orange', 'purple', 'cyan', 'magenta', 'gold', 'lime', 'geekblue', 'volcano'];
export function speakerColor(label: string | null | undefined): string | undefined {
  if (!label) return undefined;
  const m = /^S(\d+)$/.exec(label);
  let i: number;
  if (m) {
    i = Number(m[1]) - 1;
  } else {
    i = 0;
    for (const ch of label) i = (i * 31 + ch.charCodeAt(0)) >>> 0;
  }
  return SPEAKER_COLORS[i % SPEAKER_COLORS.length];
}
