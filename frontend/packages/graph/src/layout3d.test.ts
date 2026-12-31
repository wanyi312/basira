import { describe, expect, it } from 'vitest';
import { hopsFrom, layout3d, pickFocus, shellRadius } from './layout3d';

const dist = (p: { x: number; y: number; z: number }) => Math.hypot(p.x, p.y, p.z);

describe('layout3d', () => {
  const ids = ['A', 'B', 'C', 'D', 'E'];
  const links = [
    ['A', 'B'],
    ['A', 'C'],
    ['B', 'D'],
  ] as const;

  it('picks the best-connected entity as focus and counts hops; disconnected ones go one shell out', () => {
    expect(pickFocus(ids, links)).toBe('A');
    const h = hopsFrom('A', ids, links);
    expect(Object.fromEntries(h)).toEqual({ A: 0, B: 1, C: 1, D: 2, E: 3 });
  });

  it('pins the focus at the centre and puts each entity near its hop shell', () => {
    const l = layout3d(ids, links, { outer: 300 });
    expect(l.focus).toBe('A');
    expect(dist(l.positions.get('A')!)).toBe(0);
    for (const id of ['B', 'C', 'D', 'E']) {
      const want = shellRadius(l.hops.get(id)!, l.maxHop, 300);
      expect(Math.abs(dist(l.positions.get(id)!) - want)).toBeLessThan(want * 0.35);
    }
  });

  it('keeps remaining entities nearly still when one is added', () => {
    const first = layout3d(ids, links, { outer: 300 });
    const next = layout3d([...ids, 'F'], [...links, ['C', 'F']], {
      outer: 300,
      prev: first.positions,
    });
    expect(next.positions.size).toBe(6);
    const moved = Math.hypot(
      next.positions.get('B')!.x - first.positions.get('B')!.x,
      next.positions.get('B')!.y - first.positions.get('B')!.y,
      next.positions.get('B')!.z - first.positions.get('B')!.z,
    );
    expect(moved).toBeLessThan(120);
  });

  it('lays out a few hundred entities in reasonable time', () => {
    const big = Array.from({ length: 300 }, (_, i) => `N${i}`);
    const bl = big.slice(1).map((id, i) => [big[Math.floor(i / 3)], id] as const);
    const t0 = performance.now();
    const l = layout3d(big, bl, { outer: 300 });
    expect(l.positions.size).toBe(300);
    expect([...l.positions.values()].every((p) => Number.isFinite(p.x + p.y + p.z))).toBe(true);
    expect(performance.now() - t0).toBeLessThan(3000);
  });

  it('handles empty and single-entity graphs', () => {
    expect(layout3d([], [], { outer: 300 }).positions.size).toBe(0);
    expect(dist(layout3d(['X'], [], { outer: 300 }).positions.get('X')!)).toBe(0);
  });
});
