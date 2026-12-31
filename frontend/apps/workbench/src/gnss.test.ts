import { level, mapAreas, type GeoCell } from './gnss';

const ring = [
  [55, 25],
  [55.1, 25],
  [55.1, 25.1],
  [55, 25],
];

describe('gnss', () => {
  it('分档', () => {
    expect(level(null)).toBe('none');
    expect(level(0.01)).toBe('low');
    expect(level(0.05)).toBe('medium');
    expect(level(0.2)).toBe('high');
  });
  it('地图只画有边界且达到中等以上的格子', () => {
    const cells: GeoCell[] = [
      { h3: 'a', org_id: 'PUBLIC', metrics: { degraded_ratio: 0.3 }, boundary: ring },
      { h3: 'b', org_id: 'PUBLIC', metrics: { degraded_ratio: 0.01 }, boundary: ring },
      { h3: 'c', org_id: 'PUBLIC', metrics: { degraded_ratio: 0.3 } },
      { h3: 'd', org_id: 'PUBLIC', metrics: { degraded_ratio: null }, boundary: ring },
    ];
    expect(mapAreas(cells)).toEqual([{ polygon: ring }]);
  });
});
