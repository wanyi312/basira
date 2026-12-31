import { graphLink, type CorrelationGroup } from './components/Correlations';

const base: CorrelationGroup = { id: 'COR-1', confidence: 70, dimensions: ['entity'], span_hours: 1, assets: [], shared_entities: [], shared_relations: [] };

describe('correlation graph link', () => {
  it('以共同实体为种子，没有时用共同关系', () => {
    expect(graphLink({ ...base, shared_entities: [{ id: 'ENT-1', label: 'a', type: null, count: 2 }, { id: 'ENT 2', label: 'b', type: null, count: 2 }] }))
      .toBe('/graph?entity=ENT-1,ENT%202');
    expect(graphLink({ ...base, shared_relations: [{ id: 'REL-1', type: 'x', source_label: 'a', target_label: 'b', count: 2 }] }))
      .toBe('/graph?relation=REL-1');
    expect(graphLink(base)).toBeNull();
  });
});
