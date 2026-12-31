import type { OntologyDoc } from '@basira/api';
import { diffOntology, lineage, typeTree } from './ontologyDiff';

const base: OntologyDoc = {
  version: 1,
  entity_types: [
    { code: 'platform', names: { zh: '平台' }, abstract: true, properties: [] },
    { code: 'vessel', parent: 'platform', names: { zh: '船舶' }, properties: [{ code: 'mmsi', names: {}, data_type: 'string', strong_identifier: true }] },
  ],
  relation_types: [{ code: 'operated_by', names: {}, subject_types: ['platform'], object_types: ['organization'] }],
};

describe('ontology diff', () => {
  it('新增为放宽，删除和缩小约束为收紧', () => {
    const next: OntologyDoc = structuredClone(base);
    next.entity_types.push({ code: 'uav', parent: 'platform', names: { zh: '无人机' }, properties: [] });
    next.entity_types[1].properties = [];
    next.relation_types[0].subject_types = ['vessel'];
    const c = diffOntology(base, next);
    expect(c).toContainEqual({ kind: 'relax', object: 'entity_type', code: 'uav', detail: 'added' });
    expect(c).toContainEqual({ kind: 'tighten', object: 'property', code: 'vessel.mmsi', detail: 'removed' });
    expect(c).toContainEqual({ kind: 'tighten', object: 'relation_type', code: 'operated_by', detail: 'narrowed' });
  });

  it('没有变化时摘要为空；扩大约束为放宽', () => {
    expect(diffOntology(base, structuredClone(base))).toEqual([]);
    const next = structuredClone(base);
    next.relation_types[0].object_types.push('person');
    expect(diffOntology(base, next)).toEqual([{ kind: 'relax', object: 'relation_type', code: 'operated_by', detail: 'widened' }]);
  });

  it('手法：新增为放宽，停用和删除为收紧，改说明为修改', () => {
    const before: OntologyDoc = { ...structuredClone(base), method_tags: [{ code: 'loiter', names: { zh: '盘旋' } }, { code: 'transit', names: { zh: '过境' } }, { code: 'old', names: {} }] };
    const next: OntologyDoc = structuredClone(before);
    next.method_tags = [{ code: 'loiter', names: { zh: '盘旋' }, disabled: true }, { code: 'transit', names: { zh: '过境' }, description: 'passes through' }, { code: 'ais_dark', names: {} }];
    expect(diffOntology(before, next)).toEqual([
      { kind: 'tighten', object: 'method_tag', code: 'loiter', detail: 'disabled' },
      { kind: 'edit', object: 'method_tag', code: 'transit', detail: 'names' },
      { kind: 'relax', object: 'method_tag', code: 'ais_dark', detail: 'added' },
      { kind: 'tighten', object: 'method_tag', code: 'old', detail: 'removed' },
    ]);
  });

  it('类型树与祖先链', () => {
    const tree = typeTree(base.entity_types);
    expect(tree.map((n) => n.key)).toEqual(['platform']);
    expect(tree[0].children.map((n) => n.key)).toEqual(['vessel']);
    expect(lineage(base.entity_types, 'vessel')).toEqual(['vessel', 'platform']);
  });
});
