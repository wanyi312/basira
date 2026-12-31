import type { Entity, Relation } from '@basira/api';
import type { Ontology } from '@basira/ontology';

export const PUBLIC_ORG = 'PUBLIC';
export const PUBLIC_COLOR = '#8e44ad';

export type ElementKind = 'node' | 'edge';

export interface GraphElement {
  group: 'nodes' | 'edges';
  data: Record<string, unknown>;
  classes: string;
}

/** 层级标识（《前端详细设计》5.5）：候选为虚线、已确认为实线、公共对象单独配色，修正过的只加“已修正”。 */
export function tierClasses(o: { tier?: string; org_id?: string; curated?: boolean }): string[] {
  const c: string[] = [];
  if (o.org_id === PUBLIC_ORG) c.push('public');
  c.push(o.tier === 'TRUSTED' ? 'trusted' : 'candidate');
  if (o.curated) c.push('curated');
  return c;
}

export function toElements(
  nodes: Entity[],
  edges: Relation[],
  ontology: Ontology | null,
  lang: string,
): GraphElement[] {
  const ids = new Set(nodes.map((n) => n.id));
  const out: GraphElement[] = nodes.map((n) => ({
    group: 'nodes',
    data: {
      id: n.id,
      label: `${ontology?.icon(n.type) ?? '●'} ${n.label}`,
      type: n.type,
      typeName: ontology?.typeName(n.type, lang) ?? n.type,
      color: n.org_id === PUBLIC_ORG ? PUBLIC_COLOR : (ontology?.color(n.type) ?? '#8c8c8c'),
    },
    classes: tierClasses(n).join(' '),
  }));
  for (const e of edges) {
    if (!ids.has(e.source_entity_id) || !ids.has(e.target_entity_id)) continue;
    const cls = tierClasses(e);
    if (ontology?.isSymmetric(e.type)) cls.push('symmetric');
    out.push({
      group: 'edges',
      data: {
        id: e.id,
        source: e.source_entity_id,
        target: e.target_entity_id,
        label: ontology?.relationName(e.type, lang) ?? e.type,
        type: e.type,
      },
      classes: cls.join(' '),
    });
  }
  return out;
}

/** 关系的时间段：优先用观测时间（证据的素材时间），没有时用有效时间；与服务端的时间过滤一致（评审 Z48）。 */
export function timeSpan(e: Relation): [string | null, string | null] {
  return [e.first_seen ?? e.valid_from ?? null, e.last_seen ?? e.valid_to ?? null];
}

/** 时间滑块：只保留所选时间段内有效的关系（6.2）。 */
export function activeIn(e: Relation, from?: number | null, to?: number | null): boolean {
  const [start, end] = timeSpan(e);
  const vf = start ? Date.parse(start) : null;
  const vt = end ? Date.parse(end) : null;
  if (from != null && vt != null && vt < from) return false;
  if (to != null && vf != null && vf > to) return false;
  return true;
}
