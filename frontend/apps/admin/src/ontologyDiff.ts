import type { EntityType, MethodTag, OntologyDoc, RelationType } from '@basira/api';

/** 本体变更摘要（《业务服务详细设计》8.1）：放宽（新增）可直接发布；收紧（删除、缩小约束）会影响已有数据。 */
export interface Change {
  kind: 'relax' | 'tighten' | 'edit';
  object: 'entity_type' | 'relation_type' | 'property' | 'method_tag';
  code: string;
  detail: string;
}

const byCode = <T extends { code: string }>(list: T[] | undefined) => new Map((list ?? []).map((x) => [x.code, x]));

export function diffOntology(before: Partial<OntologyDoc> | null | undefined, after: Partial<OntologyDoc>): Change[] {
  const out: Change[] = [];
  const b = byCode<EntityType>(before?.entity_types);
  const a = byCode<EntityType>(after.entity_types);
  for (const [code, t] of a) {
    const old = b.get(code);
    if (!old) {
      out.push({ kind: 'relax', object: 'entity_type', code, detail: 'added' });
      continue;
    }
    if ((old.parent ?? null) !== (t.parent ?? null)) out.push({ kind: 'tighten', object: 'entity_type', code, detail: 'parent' });
    if (!old.abstract && t.abstract) out.push({ kind: 'tighten', object: 'entity_type', code, detail: 'abstract' });
    if (JSON.stringify(old.names) !== JSON.stringify(t.names) || old.description !== t.description) out.push({ kind: 'edit', object: 'entity_type', code, detail: 'names' });
    const bp = byCode(old.properties);
    const ap = byCode(t.properties);
    for (const [pc, p] of ap) {
      const op = bp.get(pc);
      if (!op) out.push({ kind: 'relax', object: 'property', code: `${code}.${pc}`, detail: 'added' });
      else if (op.data_type !== p.data_type || (op.pattern ?? '') !== (p.pattern ?? '')) out.push({ kind: 'tighten', object: 'property', code: `${code}.${pc}`, detail: 'type' });
      else if (JSON.stringify(op) !== JSON.stringify(p)) out.push({ kind: 'edit', object: 'property', code: `${code}.${pc}`, detail: 'names' });
    }
    for (const pc of bp.keys()) if (!ap.has(pc)) out.push({ kind: 'tighten', object: 'property', code: `${code}.${pc}`, detail: 'removed' });
  }
  for (const code of b.keys()) if (!a.has(code)) out.push({ kind: 'tighten', object: 'entity_type', code, detail: 'removed' });

  const br = byCode<RelationType>(before?.relation_types);
  const ar = byCode<RelationType>(after.relation_types);
  for (const [code, r] of ar) {
    const old = br.get(code);
    if (!old) {
      out.push({ kind: 'relax', object: 'relation_type', code, detail: 'added' });
      continue;
    }
    const lost = (x: string[] = [], y: string[] = []) => x.some((c) => !y.includes(c));
    const gained = (x: string[] = [], y: string[] = []) => y.some((c) => !x.includes(c));
    if (lost(old.subject_types, r.subject_types) || lost(old.object_types, r.object_types)) out.push({ kind: 'tighten', object: 'relation_type', code, detail: 'narrowed' });
    else if (gained(old.subject_types, r.subject_types) || gained(old.object_types, r.object_types)) out.push({ kind: 'relax', object: 'relation_type', code, detail: 'widened' });
    else if (JSON.stringify(old) !== JSON.stringify(r)) out.push({ kind: 'edit', object: 'relation_type', code, detail: 'names' });
  }
  for (const code of br.keys()) if (!ar.has(code)) out.push({ kind: 'tighten', object: 'relation_type', code, detail: 'removed' });

  const bm = byCode<MethodTag>(before?.method_tags);
  const am = byCode<MethodTag>(after.method_tags);
  for (const [code, m] of am) {
    const old = bm.get(code);
    if (!old) out.push({ kind: 'relax', object: 'method_tag', code, detail: 'added' });
    else if (!old.disabled && m.disabled) out.push({ kind: 'tighten', object: 'method_tag', code, detail: 'disabled' });
    else if (JSON.stringify(old) !== JSON.stringify(m)) out.push({ kind: 'edit', object: 'method_tag', code, detail: 'names' });
  }
  for (const code of bm.keys()) if (!am.has(code)) out.push({ kind: 'tighten', object: 'method_tag', code, detail: 'removed' });
  return out;
}

/** 类型树：按 parent 组织；父类型缺失的作为根。 */
export interface TypeNode {
  key: string;
  type: EntityType;
  children: TypeNode[];
}

export function typeTree(types: EntityType[]): TypeNode[] {
  const nodes = new Map(types.map((t) => [t.code, { key: t.code, type: t, children: [] as TypeNode[] }]));
  const roots: TypeNode[] = [];
  for (const n of nodes.values()) {
    const p = n.type.parent ? nodes.get(n.type.parent) : undefined;
    if (p && p !== n) p.children.push(n);
    else roots.push(n);
  }
  return roots;
}

/** 某类型及其祖先：关系约束对子类型同样适用。 */
export function lineage(types: EntityType[], code: string): string[] {
  const m = new Map(types.map((t) => [t.code, t]));
  const out: string[] = [];
  let c: string | null | undefined = code;
  while (c && !out.includes(c)) {
    out.push(c);
    c = m.get(c)?.parent;
  }
  return out;
}
