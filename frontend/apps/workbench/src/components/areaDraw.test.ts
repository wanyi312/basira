import { describe, expect, it } from 'vitest';
import { areaToCondition, conditionToArea, distanceKm, watchAreas } from './areaDraw';

describe('areaDraw', () => {
  it('measures great-circle distance', () => {
    expect(distanceKm({ lat: 0, lng: 0 }, { lat: 0, lng: 1 })).toBeCloseTo(111.19, 1);
  });

  it('turns a drawn polygon into a within_polygon condition and back', () => {
    const c = areaToCondition({ polygon: [[56.123456, 26.5], [57, 26.5], [57, 27]] })!;
    expect(c).toEqual({ op: 'within_polygon', value: '56.1235, 26.5; 57, 26.5; 57, 27' });
    expect(conditionToArea(c.op, c.value)).toEqual({ polygon: [[56.1235, 26.5], [57, 26.5], [57, 27]] });
  });

  it('turns a circle into within_km (lat, lng) with a rounded radius', () => {
    const c = areaToCondition({ center: { lat: 26.56, lng: 56.25 }, radius_km: 123.456 })!;
    expect(c).toEqual({ op: 'within_km', value: '26.56, 56.25', radius_km: 123.5 });
    expect(conditionToArea(c.op, c.value, c.radius_km)).toEqual({ center: { lat: 26.56, lng: 56.25 }, radius_km: 123.5 });
  });

  it('rejects incomplete shapes', () => {
    expect(areaToCondition({ polygon: [[1, 2], [3, 4]] })).toBeNull();
    expect(areaToCondition({ center: { lat: 1, lng: 2 } })).toBeNull();
    expect(conditionToArea('within_polygon', '1, 2; 3, 4')).toBeNull();
    expect(conditionToArea('within_km', '26, 56')).toBeNull();
    expect(conditionToArea('eq', 'x')).toBeNull();
  });

  it('lists areas of active watchlists only, numbered per list', () => {
    const a = { polygon: [[1, 1], [2, 1], [2, 2]] };
    const out = watchAreas([
      { id: 'W1', name: '海峡', status: 'ACTIVE', items: [{ kind: 'KEYWORD' }, { kind: 'AREA', area: a }, { kind: 'AREA', area: { center: { lat: 1, lng: 1 }, radius_km: 5 } }] },
      { id: 'W2', name: '停用', status: 'ARCHIVED', items: [{ kind: 'AREA', area: a }] },
    ]);
    expect(out.map((n) => [n.key, n.watchlist, n.index])).toEqual([['W1#1', '海峡', 1], ['W1#2', '海峡', 2]]);
  });
});
