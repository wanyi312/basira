import { describe, expect, it } from 'vitest';
import { crossPlatformEvents, firstReport, type EventGroup } from './sameEvent';

const g = (id: string, count: number, first: string, assets: [string, string][] = []): EventGroup => ({
  id, confidence: 70, dimensions: ['entity'], span_hours: 1,
  assets: assets.map(([aid, at]) => ({ id: aid, title: aid, source_type: 'news', captured_at: at, org_id: 'PUBLIC' })),
  shared_entities: [], shared_relations: [], platform_count: count,
  platforms: Array.from({ length: count }, (_, i) => ({ key: `S${i}`, source_id: `S${i}`, source_type: 'news', first_at: first, first_asset_id: 'x', count: 1 })),
});

describe('crossPlatformEvents', () => {
  it('keeps events with at least two platforms, most platforms first, then newest', () => {
    const out = crossPlatformEvents([g('a', 1, '2026-12-28T01:00:00Z'), g('b', 2, '2026-12-28T01:00:00Z'),
      g('c', 3, '2026-12-27T01:00:00Z'), g('d', 2, '2026-12-28T05:00:00Z')]);
    expect(out.map((x) => x.id)).toEqual(['c', 'd', 'b']);
  });
  it('first report is the earliest asset', () => {
    expect(firstReport(g('a', 2, '', [['x2', '2026-12-28T02:00:00Z'], ['x1', '2026-12-28T01:00:00Z']])).id).toBe('x1');
  });
});

describe('fact check colours', () => {
  it('maps verdicts and claim states', async () => {
    const { verdictColor, claimColor } = await import('./sameEvent');
    expect(verdictColor('high')).toBe('success');
    expect(verdictColor('unverified')).toBe('default');
    expect(claimColor('contradicted')).toBe('error');
    expect(claimColor('disputed')).toBe('warning');
  });
});
