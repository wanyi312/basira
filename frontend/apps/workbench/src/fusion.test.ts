import { describe, expect, it } from 'vitest';
import type { Relation } from '@basira/api';
import {
  alertWindow,
  basisFor,
  byStrength,
  clipTrack,
  isJump,
  splitAtJumps,
  judgmentWarnings,
  likelihoodCode,
  mapWindow,
  newSessionLink,
  prefillStatement,
  prefillStructured,
  relationsOnDay,
  seedFromParams,
  timeline,
  togglePin,
  trackStats,
  windowChunks,
} from './fusion';

const ev = (id: string, fam: string, at: string) => ({ id, source_family: fam, captured_at: at, asset_id: 'A' });

describe('fusion workbench helpers', () => {
  it('builds and parses new-session links, dropping invalid ids', () => {
    const link = newSessionLink({ entity: ['ENT-1', 'ENT-2'], asset: ['AST-1'] });
    expect(link).toBe('/fusion/new?entity=ENT-1%2CENT-2&asset=AST-1');
    const seed = seedFromParams(new URLSearchParams('entity=ENT-1,bad id,ENT-2&relation=REL-1&asset='));
    expect(seed).toEqual({ entity_ids: ['ENT-1', 'ENT-2'], relation_ids: ['REL-1'], asset_ids: [], tracks: [] });
  });

  it('carries tracks and a window through new-session links', () => {
    const w = { from: '2026-12-27T00:00:00.000Z', to: '2026-12-28T00:00:00.000Z' };
    const link = newSessionLink({ track: [{ kind: 'AIR', key: '4B1805', label: 'DLH 4~A' }, { kind: 'VESSEL', key: '273111222' }], window: w });
    const seed = seedFromParams(new URLSearchParams(link.split('?')[1]));
    expect(seed.tracks).toEqual([
      { kind: 'AIR', track_key: '4b1805', label: 'DLH 4~A' },
      { kind: 'VESSEL', track_key: '273111222', label: null },
    ]);
    expect(seed.window).toEqual(w);
    // 航迹键不合法、时间窗超过 72 小时的都丢掉
    const bad = seedFromParams(new URLSearchParams('track=AIR~a%2Fb&track=SHIP~123&from=2026-12-20T00:00:00Z&to=2026-12-28T00:00:00Z'));
    expect(bad.tracks).toEqual([]);
    expect(bad.window).toBeUndefined();
  });

  it('computes alert and map windows and splits them into 24-hour chunks', () => {
    expect(alertWindow('2026-12-28T05:00:00Z', '2026-12-28T06:00:00Z')).toEqual({ from: '2026-12-28T04:00:00.000Z', to: '2026-12-28T07:00:00.000Z' });
    // 告警持续太久：保留最后 72 小时
    expect(alertWindow('2026-12-01T00:00:00Z', '2026-12-28T00:00:00Z')?.from).toBe('2026-12-25T01:00:00.000Z');
    const now = Date.parse('2026-12-28T12:00:00Z');
    expect(mapWindow(undefined, null, now)).toEqual({ from: '2026-12-27T12:00:00.000Z', to: '2026-12-28T12:00:00.000Z' });
    const w = { from: '2026-12-26T00:00:00Z', to: '2026-12-28T06:00:00Z' };
    expect(mapWindow(w, '2026-12-20', now)).toBe(w);
    expect(windowChunks(w).map((c) => c.to)).toEqual(['2026-12-27T00:00:00.000Z', '2026-12-28T00:00:00.000Z', '2026-12-28T06:00:00.000Z']);
  });

  it('clips a track at a moment and summarises it', () => {
    const pts = [
      { ts: '2026-12-28T00:00:00Z', lat: 1, lng: 2, altitude_ft: 1000, speed_kt: 100, callsign: 'ABC1 ' },
      { ts: '2026-12-28T00:10:00Z', lat: 1.1, lng: 2.1, altitude_ft: 9000, speed_kt: 300, callsign: 'ABC1' },
      { ts: '2026-12-28T00:20:00Z', lat: 1.2, lng: 2.2, callsign: 'XYZ' },
    ];
    expect(clipTrack(pts, Date.parse('2026-12-28T00:15:00Z'))).toEqual({ line: [[2, 1], [2.1, 1.1]], segments: [[[2, 1], [2.1, 1.1]]], head: pts[1] });
    expect(clipTrack(pts, Date.parse('2026-12-27T00:00:00Z')).head).toBeNull();
    expect(trackStats(pts)).toMatchObject({ points: 3, altMax: 9000, speedMax: 300, callsigns: ['ABC1', 'XYZ'] });
  });

  it('prefills structured assessment fields from the brief', () => {
    expect(likelihoodCode('很可能')).toBe('very_likely');
    expect(likelihoodCode('Roughly even chance')).toBe('roughly_even');
    expect(likelihoodCode('大致可能')).toBeUndefined();
    const p = prefillStructured({
      bluf: 'x',
      key_judgments: [{ text: 'a', likelihood: '几乎肯定', citations: ['S1'] }],
      evidence: '',
      counter: '',
      alternatives: '- 例行补给 [S2]\n2. 躲避恶劣天气\n\n',
      gaps: [{ text: '确切位置 [S1]', suggestion: '调取 AIS' }, { text: ' ', suggestion: null }],
    });
    expect(p).toEqual({ likelihood: 'almost_certain', alternatives: ['例行补给', '躲避恶劣天气'], gaps: [{ gap: '确切位置', suggestion: '调取 AIS' }] });
    expect(prefillStructured(undefined)).toEqual({ alternatives: [], gaps: [] });
  });

  it('buckets evidence by day and family and finds relations on a day', () => {
    const evidence = {
      R1: { total: 2, items: [ev('1', 'osint', '2026-12-20T08:00:00Z'), ev('2', 'sigint', '2026-12-21T01:00:00Z')] },
      R2: { total: 1, items: [ev('3', 'osint', '2026-12-20T22:00:00Z')] },
    };
    expect(timeline(evidence)).toEqual([
      { day: '2026-12-20', counts: { osint: 2 }, total: 2 },
      { day: '2026-12-21', counts: { sigint: 1 }, total: 1 },
    ]);
    expect([...relationsOnDay(evidence, '2026-12-21')]).toEqual(['R1']);
  });

  it('sorts relations by corroboration strength, then score', () => {
    const rel = (id: string, s?: string) => ({ id, corroboration_strength: s }) as unknown as Relation;
    const corr = { B: { relation_id: 'B', strength: 'mid' as const, weighted_score: 0.4, dimensions: {}, missing: [] },
      C: { relation_id: 'C', strength: 'mid' as const, weighted_score: 0.7, dimensions: {}, missing: [] } };
    expect(byStrength([rel('A'), rel('B'), rel('C'), rel('D', 'strong')], corr).map((r) => r.id)).toEqual(['D', 'C', 'B', 'A']);
  });

  it('uses pinned objects as the basis, otherwise the cited entities and relations', () => {
    const versions = new Map([['ENT-1', 3], ['REL-1', 2]]);
    expect(basisFor([{ type: 'entity', id: 'ENT-1', version: 1 }], [], versions)).toEqual([{ type: 'entity', id: 'ENT-1', version: 3 }]);
    expect(
      basisFor([], [
        { id: 'S1', type: 'relation', object_id: 'REL-1' },
        { id: 'S2', type: 'assessment', object_id: 'ASM-1' },
        { id: 'S3', type: 'relation', object_id: 'REL-1' },
      ], versions),
    ).toEqual([{ type: 'relation', id: 'REL-1', version: 2 }]);
  });

  it('prefills the statement without citation marks', () => {
    const s = { bluf: 'Likely docked [S1].', key_judgments: [{ text: 'likely docked [S1][S2]', likelihood: 'likely', citations: ['S1'] }],
      evidence: '', counter: '', alternatives: '', gaps: [] };
    expect(prefillStatement(s, '', '(AI draft)')).toBe('(AI draft)\nLikely docked.\n- likely docked');
    expect(prefillStatement(undefined, 'Answer [S3].', 'M')).toBe('M\nAnswer.');
  });

  it('toggles pins and flags weak judgements', () => {
    const p = togglePin([], { type: 'entity', id: 'E' });
    expect(p).toHaveLength(1);
    expect(togglePin(p, { type: 'entity', id: 'E' })).toHaveLength(0);
    expect(judgmentWarnings({ text: 'x', likelihood: null, citations: [] })).toEqual(['noCitation', 'unknownLikelihood']);
  });

  it('splits tracks at impossible jumps', () => {
    // 实例：占位地址 000001，62 秒内从迪拜跳到釜山，又跳回迪拜
    const pts = [
      { ts: '2026-12-29T00:09:28Z', lat: 24.83699, lng: 55.22218 },
      { ts: '2026-12-29T00:10:28Z', lat: 24.74021, lng: 55.17697 },
      { ts: '2026-12-29T00:11:30Z', lat: 35.08838, lng: 128.6883 },
      { ts: '2026-12-29T00:12:34Z', lat: 35.06426, lng: 128.70483 },
      { ts: '2026-12-29T00:15:28Z', lat: 24.83119, lng: 55.34154 },
    ];
    expect(splitAtJumps(pts).map((s) => s.length)).toEqual([2, 2, 1]);
    expect(isJump(pts[0], pts[1])).toBe(false);
    // 船舶门槛更低：10 分钟 30 公里（约 97 节）不算跳点，10 分钟 40 公里算
    expect(isJump({ ts: '2026-12-29T00:00:00Z', lat: 0, lng: 0 }, { ts: '2026-12-29T00:10:00Z', lat: 0, lng: 0.27 }, 'VESSEL')).toBe(false);
    expect(isJump({ ts: '2026-12-29T00:00:00Z', lat: 0, lng: 0 }, { ts: '2026-12-29T00:10:00Z', lat: 0, lng: 0.36 }, 'VESSEL')).toBe(true);
  });
});
