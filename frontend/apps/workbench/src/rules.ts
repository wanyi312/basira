/**
 * 告警规则条件的字段与运算符白名单，与业务服务 RuleDef 一致（《业务服务详细设计》告警规则）。
 * 界面上的条件以文本输入，提交前转换为后端格式。
 */
export const RULE_TYPES = ['content', 'geofence', 'track_anomaly', 'corroboration', 'graph_pattern'] as const;
export type RuleType = (typeof RULE_TYPES)[number];

const TEXT = ['eq', 'ne', 'in', 'contains', 'regex'];
const ENUM = ['eq', 'ne', 'in'];
const NUM = ['eq', 'ne', 'gt', 'lt'];
const GEO = ['within_km', 'within_polygon'];
const BOOL = ['eq'];

const TRACK = {
  position: GEO, ground_speed_kt: NUM, altitude_ft: NUM, track_kind: ENUM, category: ENUM, callsign: TEXT, squawk: ENUM,
  // 身份核对（doc/身份不符航迹规则设计.md）
  identity_mismatch: BOOL, callsign_changed: BOOL, address_invalid: BOOL, country_mismatch: BOOL, reg_country: ENUM, operator_country: ENUM,
};

/** 布尔字段：值为 true / false，界面上用下拉选择。 */
export const BOOL_FIELDS = new Set(['watchlist_hit', 'identity_mismatch', 'callsign_changed', 'address_invalid', 'country_mismatch']);

/** 航迹类型、细分类别的取值（与信源服务的航迹点一致）：界面上用下拉选择。 */
export const CHOICES: Record<string, readonly string[]> = {
  track_kind: ['AIR', 'VESSEL'],
  category: [
    'commercial', 'private', 'business_jet', 'military', 'tracked',
    'cargo', 'tanker', 'passenger', 'fishing', 'military_vessel', 'carrier', 'yacht', 'other', 'unknown',
  ],
};

export const FIELDS: Record<RuleType, Record<string, string[]>> = {
  content: { text: TEXT, language: ENUM, source_type: ENUM, entity_type: ENUM, identifier: ENUM, relation_type: ENUM, watchlist_hit: BOOL, platform_count: NUM },
  geofence: TRACK,
  track_anomaly: { ...TRACK, gap_minutes: NUM, climb_fpm: NUM, heading_change_deg: NUM },
  corroboration: { strength: ENUM, relation_type: ENUM, weighted_score: NUM, watchlist_hit: BOOL },
  graph_pattern: {
    change: ENUM, relation_type: ENUM, relation_state: ENUM, tier: ENUM, entity_type: ENUM, entity_id: ENUM, label: TEXT, watchlist_hit: BOOL,
  },
};

/** graph_pattern 的 change 字段取值。 */
export const GRAPH_CHANGES = ['entity_created', 'entity_updated', 'relation_created', 'relation_updated'] as const;

/** 试运行结果（POST /alert-rules:dry-run）。 */
export interface DryRunResult {
  days: number;
  from: string;
  facts_scanned: number;
  truncated: boolean;
  /** 超出上限时只算了最近的记录：实际覆盖的起始时间 */
  covered_from?: string;
  matched: number;
  alerts: number;
  merged_hits: number;
  subjects: number;
  per_day: { date: string; alerts: number }[];
  samples: { subject_key: string; at: string }[];
  sampled: boolean;
  sample_minutes?: number;
  /** 态势全球航迹（只判断不保存）的抽样间隔 */
  unarchived_sample_minutes?: number;
}

/** 超出上限时实际覆盖的小时数（向上取整）。 */
export function coveredHours(d: Pick<DryRunResult, 'covered_from'>, now = Date.now()): number {
  if (!d.covered_from) return 0;
  return Math.max(1, Math.ceil((now - Date.parse(d.covered_from)) / 3_600_000));
}

export const NUMERIC_FIELDS = new Set(['ground_speed_kt', 'altitude_ft', 'gap_minutes', 'climb_fpm', 'heading_change_deg', 'weighted_score']);

export interface UiCondition {
  field: string;
  op: string;
  /** 下拉多选（in）时为数组。 */
  value?: string | string[];
  radius_km?: number;
}

export interface Condition {
  field: string;
  op: string;
  value: unknown;
  radius_km?: number;
}

export class ConditionError extends Error {}

function nums(s: string): number[] {
  return s.split(/[,\s]+/).filter(Boolean).map((x) => {
    const n = Number(x);
    if (!Number.isFinite(n)) throw new ConditionError(x);
    return n;
  });
}

/** 界面输入 → 后端条件。值格式不对时抛出 ConditionError。 */
export function toCondition(c: UiCondition): Condition {
  const raw = (Array.isArray(c.value) ? c.value.join(',') : (c.value ?? '')).trim();
  switch (c.op) {
    case 'within_km': {
      const [lat, lng] = nums(raw);
      if (lat === undefined || lng === undefined || Math.abs(lat) > 90 || Math.abs(lng) > 180) throw new ConditionError(raw);
      if (!c.radius_km || c.radius_km <= 0 || c.radius_km > 5000) throw new ConditionError('radius_km');
      return { field: c.field, op: c.op, value: { lat, lng }, radius_km: c.radius_km };
    }
    case 'within_polygon': {
      const pts = raw.split(';').map((p) => p.trim()).filter(Boolean).map((p) => {
        const [lng, lat] = nums(p);
        if (lat === undefined || lng === undefined) throw new ConditionError(p);
        return [lng, lat];
      });
      if (pts.length < 3) throw new ConditionError(raw);
      return { field: c.field, op: c.op, value: pts };
    }
    case 'in': {
      const list = raw.split(/[,，]/).map((x) => x.trim()).filter(Boolean);
      if (list.length === 0) throw new ConditionError(raw);
      return { field: c.field, op: c.op, value: list };
    }
    default:
      if (BOOL_FIELDS.has(c.field)) return { field: c.field, op: c.op, value: raw !== 'false' };
      if (!raw) throw new ConditionError('empty');
      if (NUMERIC_FIELDS.has(c.field)) {
        const n = Number(raw);
        if (!Number.isFinite(n)) throw new ConditionError(raw);
        return { field: c.field, op: c.op, value: n };
      }
      if (c.op === 'regex' && raw.length > 200) throw new ConditionError('regex');
      return { field: c.field, op: c.op, value: raw };
  }
}

/** 后端条件 → 界面输入（编辑已有规则）。 */
export function toUi(c: Condition): UiCondition {
  const v = c.value;
  if (c.op === 'within_km' && v && typeof v === 'object') {
    const p = v as { lat: number; lng: number };
    return { field: c.field, op: c.op, value: `${p.lat}, ${p.lng}`, radius_km: c.radius_km };
  }
  if (c.op === 'within_polygon' && Array.isArray(v)) {
    return { field: c.field, op: c.op, value: (v as number[][]).map((p) => `${p[0]}, ${p[1]}`).join('; ') };
  }
  if (Array.isArray(v)) return { field: c.field, op: c.op, value: CHOICES[c.field] ? v.map(String) : v.join(', ') };
  return { field: c.field, op: c.op, value: String(v ?? '') };
}
