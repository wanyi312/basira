import { activeIn, toElements } from './elements';
import type { Entity, Relation } from '@basira/api';

const e = (id: string, extra: Partial<Entity> = {}): Entity =>
  ({ id, org_id: 'ORG-A', type: 'person', label: id, tier: 'CANDIDATE', state: 'active', version: 1, ...extra }) as Entity;
const r = (id: string, s: string, t: string, extra: Partial<Relation> = {}): Relation =>
  ({ id, org_id: 'ORG-A', source_entity_id: s, target_entity_id: t, type: 'member_of', tier: 'CANDIDATE', state: 'active', version: 1, ...extra }) as Relation;

describe('graph elements', () => {
  it('候选、可信、公共、已修正分别标识；不画两端不在画布上的边', () => {
    const els = toElements(
      [e('A'), e('B', { tier: 'TRUSTED' }), e('P', { org_id: 'PUBLIC', curated: true })],
      [r('R1', 'A', 'B', { tier: 'TRUSTED' }), r('R2', 'A', 'X')],
      null,
      'zh-CN',
    );
    const cls = Object.fromEntries(els.map((x) => [x.data.id, x.classes]));
    expect(cls.A).toBe('candidate');
    expect(cls.B).toBe('trusted');
    expect(cls.P).toBe('public candidate curated');
    expect(cls.R1).toBe('trusted');
    expect(cls.R2).toBeUndefined();
  });

  it('时间范围过滤', () => {
    const rel = r('R', 'A', 'B', { valid_from: '2026-01-01T00:00:00Z', valid_to: '2026-02-01T00:00:00Z' });
    expect(activeIn(rel, Date.parse('2026-01-15T00:00:00Z'), null)).toBe(true);
    expect(activeIn(rel, Date.parse('2026-03-01T00:00:00Z'), null)).toBe(false);
    expect(activeIn(rel, null, Date.parse('2025-12-01T00:00:00Z'))).toBe(false);
    expect(activeIn(r('S', 'A', 'B'), 0, 1)).toBe(true);
  });

  it('没有有效时间时按观测时间过滤（评审 Z48）', () => {
    const rel = r('R', 'A', 'B', { first_seen: '2023-05-01T00:00:00Z', last_seen: '2023-06-01T00:00:00Z' });
    expect(activeIn(rel, Date.parse('2026-01-01T00:00:00Z'), null)).toBe(false);
    expect(activeIn(rel, Date.parse('2023-05-15T00:00:00Z'), Date.parse('2023-05-20T00:00:00Z'))).toBe(true);
  });
});
