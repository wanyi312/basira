/** 后端响应字段为 snake_case。这里只列前端用到的字段，后端新增字段不影响前端。 */

export type Row = Record<string, unknown>;

export interface Tokens {
  access_token: string;
  access_expires_at: string;
  /** 网关会把 refresh_token 移入 HttpOnly Cookie 并从响应中删除，前端永远拿不到。 */
  refresh_token?: string;
  session_expires_at?: string;
}

export type LoginStep = 'DONE' | 'MFA_REQUIRED' | 'MFA_ENROLL_REQUIRED' | 'PASSWORD_CHANGE_REQUIRED';

export interface LoginResult {
  step: LoginStep;
  ticket?: string | null;
  tokens?: Tokens | null;
  recovery_codes?: string[] | null;
}

export interface Enrollment {
  otpauth_uri: string;
  secret: string;
}

export interface Me {
  account_id: string;
  employee_no: string;
  display_name: string;
  org_id: string;
  org_name: string;
  roles: string[];
  permissions: string[];
  delegation_grant_id?: string | null;
  read_only: boolean;
  idle_minutes?: number;
  /** 本组织设置（账号权限服务 /org/settings）。 */
  org_settings?: { workbench_watermark?: boolean };
}

export const CLASSIFICATIONS = ['UNCLASSIFIED', 'INTERNAL', 'CONFIDENTIAL', 'SECRET'] as const;
export type Classification = (typeof CLASSIFICATIONS)[number];

export type Tier = 'CANDIDATE' | 'TRUSTED';

export interface Names {
  zh?: string;
  en?: string;
  ar?: string;
}

export interface OntologyProperty {
  code: string;
  names: Names;
  data_type: string;
  strong_identifier?: boolean;
  pattern?: string;
  unit?: string;
  enum_values?: string[];
  /** 枚举值的三语名称：取值 → 名称；没有的显示取值本身。 */
  enum_names?: Record<string, Names>;
  /** 显示格式：country = 两位国家代码，显示为当前语言的国名。 */
  format?: 'country';
  /** 给模型的说明（写进抽取提示词）。 */
  description?: string;
  multi?: boolean;
}

export interface EntityType {
  code: string;
  parent?: string | null;
  names: Names;
  abstract?: boolean;
  extractable?: boolean;
  aliases?: string[];
  description?: string;
  properties: OntologyProperty[];
}

export interface RelationType {
  code: string;
  names: Names;
  subject_types: string[];
  object_types: string[];
  symmetric?: boolean;
  temporal?: boolean;
  inverse_code?: string;
}

export interface OntologyDoc {
  version: number;
  entity_types: EntityType[];
  relation_types: RelationType[];
  method_tags?: MethodTag[];
}

/** 手法标签（doc/航迹参与交叉印证设计.md 3.2）：description 是给模型的定义。 */
export interface MethodTag {
  code: string;
  names: Names;
  description?: string;
  disabled?: boolean;
}

export interface Entity {
  id: string;
  org_id: string;
  type: string;
  label: string;
  aliases?: string[];
  identifiers?: Record<string, unknown>;
  properties?: Record<string, unknown>;
  public_entity_id?: string | null;
  curated?: boolean;
  /** 坐标；地点类实体另有来源（manual 人工、text 原文、gazetteer 地名库）、精度（公里）和地名库记录。 */
  geo?: { lat: number; lng: number; source?: 'manual' | 'text' | 'gazetteer' | null; precision_km?: number | null; ref?: string | null } | null;
  tier: Tier;
  state: string;
  machine_confidence?: number | null;
  first_seen?: string;
  last_seen?: string;
  merged_into?: string | null;
  promoted_by_approval?: string | null;
  version: number;
  /** 属性冲突：同一属性有不同来源的不同取值，属性 → 取值个数（评审 R5-P04）。 */
  property_conflicts?: Record<string, number>;
}

/** 属性值（按来源保存，评审 R5-P04）。 */
export interface PropertyValue {
  id: string;
  entity_id: string;
  property: string;
  value: unknown;
  source_kind: 'manual' | 'extracted' | 'legacy';
  asset_id?: string | null;
  segment_id?: string | null;
  reliability?: string | null;
  credibility?: number | null;
  note?: string | null;
  asserted_by?: string | null;
  asserted_at: string;
  merged_from?: string | null;
  retracted_at?: string | null;
  retracted_by?: string | null;
  retract_reason?: string | null;
  displayed: boolean;
}

export interface Relation {
  id: string;
  org_id: string;
  source_entity_id: string;
  target_entity_id: string;
  type: string;
  valid_from?: string | null;
  valid_to?: string | null;
  /** 观测时间：最早、最晚一条证据的素材时间（评审 Z48） */
  first_seen?: string | null;
  last_seen?: string | null;
  description?: string | null;
  tier: Tier;
  state: string;
  curated?: boolean;
  machine_confidence?: number | null;
  corroboration_strength?: string | null;
  version: number;
}

export interface Subgraph {
  nodes: Entity[];
  edges: Relation[];
  truncated?: boolean;
}

export interface Alert {
  id: string;
  rule_id: string;
  severity: 'low' | 'medium' | 'high' | 'critical';
  status: string;
  title: string;
  subject?: Row;
  hit_count: number;
  assignee_id?: string | null;
  sla_due_at?: string | null;
  /** 时限阶段：ACK 等待认领、HANDLE 等待处置、ESCALATED 等待升级对象接手（评审 Z51、Z52） */
  sla_stage?: 'ACK' | 'HANDLE' | 'ESCALATED' | null;
  /** 升级对象：角色代码或账号 ID */
  escalated_to?: string | null;
  first_hit_at: string;
  last_hit_at: string;
  closed_at?: string | null;
  pending_approval?: boolean;
  version: number;
  hits?: { hit_at: string; evidence: Row }[];
  history?: Row[];
}

export interface ApprovalTask {
  task_id: string;
  approval_id: string;
  biz_type: string;
  biz_id: string;
  title: string;
  node_name?: string;
  status?: string;
  due_at?: string | null;
  submitter_name?: string;
  submitted_at?: string;
}

export interface Page<T> {
  items: T[];
  has_more?: boolean;
}

/** GET /graph/resolve 的一项：候选实体和命中的匹配键。 */
export interface ResolveHit {
  entity: Entity;
  matched_keys: string[];
  identifier_match: boolean;
}

/** 从 /graph/resolve 的结果中取出实体（结果已按匹配程度排序）。 */
export function resolvedEntities(hits: readonly ResolveHit[] | undefined): Entity[] {
  return (hits ?? []).map((h) => h.entity).filter((e): e is Entity => !!e && !!e.id);
}
