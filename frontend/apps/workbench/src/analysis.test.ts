import { describe, expect, it } from 'vitest';
import {
  entityActions, excerptFromSelection, formatOf, groupEntities, joinedText, peaks, phaseOf, relationActions, type GraphEntity,
  type GraphRelation, type Segment, segmentAt, speakerColor, speakerLanes, reasonKey,
} from './analysis/model';

const seg = (id: string, seq: number, text: string, start?: number, end?: number, speaker?: string): Segment => ({
  id, seq, text, start_ms: start, end_ms: end, speaker_label: speaker,
});

describe('document and audio analysis helpers', () => {
  it('joins segment text in order within the model limit', () => {
    const s = [seg('b', 2, 'second'), seg('a', 1, 'first'), seg('c', 3, '  ')];
    expect(joinedText(s)).toBe('first\nsecond');
    expect(joinedText(s, 8)).toBe('first');
    expect(joinedText([seg('x', 1, 'abcdefghij')], 4)).toBe('abcd');
  });

  it('finds the segment being played and builds speaker lanes', () => {
    const s = [seg('1', 1, 'a', 0, 1000, 'S1'), seg('2', 2, 'b', 1000, 2500, 'S2'), seg('3', 3, 'c', 2500, 3000, 'S1'), seg('4', 4, 'd')];
    expect(segmentAt(s, 1200)?.id).toBe('2');
    expect(segmentAt(s, 5000)).toBeUndefined();
    const lanes = speakerLanes(s);
    expect(lanes.map((l) => l.speaker)).toEqual(['S1', 'S2']);
    expect(lanes[0].spans.map((x) => x.segmentId)).toEqual(['1', '3']);
    expect(speakerColor('S2', ['S1', 'S2'])).not.toBe(speakerColor('S1', ['S1', 'S2']));
  });

  it('turns a selection inside one segment into an excerpt', () => {
    const s = [seg('1', 1, 'The convoy left at dawn.', 1000, 4000)];
    expect(excerptFromSelection('  convoy   left ', '1', s)).toEqual({ text: 'convoy left', segment_id: '1', start_ms: 1000, end_ms: 4000 });
    expect(excerptFromSelection('', '1', s)).toBeNull();
    expect(excerptFromSelection('x', null, s)).toBeNull();
    expect(excerptFromSelection('x', 'nope', s)).toBeNull();
  });

  it('normalizes waveform peaks', () => {
    const p = peaks(new Float32Array([0, 0.5, -1, 0.25]), 2);
    expect(p).toEqual([0.5, 1]);
    expect(peaks(new Float32Array([]), 10)).toEqual([]);
  });

  it('allows review actions only on own candidates', () => {
    const r = (o: Partial<GraphRelation>): GraphRelation => ({
      id: 'R', org_id: 'ORG-A', type: 't', source_entity_id: 'a', target_entity_id: 'b', tier: 'CANDIDATE', state: 'system_discovered', version: 1, ...o,
    });
    expect(relationActions(r({}), 'ORG-A')).toEqual({ verify: true, deny: true, restore: false });
    expect(relationActions(r({ state: 'denied' }), 'ORG-A')).toEqual({ verify: false, deny: false, restore: true });
    expect(relationActions(r({ tier: 'TRUSTED', state: 'verified' }), 'ORG-A')).toEqual({ verify: false, deny: false, restore: false });
    expect(relationActions(r({ org_id: 'PUBLIC' }), 'ORG-A')).toEqual({ verify: false, deny: false, restore: false });
    const e = (o: Partial<GraphEntity>): GraphEntity => ({ id: 'E', org_id: 'ORG-A', type: 'person', label: 'x', tier: 'CANDIDATE', state: 'active', version: 1, ...o });
    expect(entityActions(e({}), 'ORG-A')).toEqual({ deny: true, restore: false });
    expect(entityActions(e({ state: 'denied' }), 'ORG-A')).toEqual({ deny: false, restore: true });
    expect(entityActions(e({ tier: 'TRUSTED' }), 'ORG-A')).toEqual({ deny: false, restore: false });
  });

  it('groups entities by type with rejected ones last', () => {
    const e = (id: string, type: string, label: string, state = 'active'): GraphEntity => ({ id, org_id: 'O', type, label, tier: 'CANDIDATE', state, version: 1 });
    const g = groupEntities([e('1', 'person', 'Zed'), e('2', 'person', 'Amy', 'denied'), e('3', 'vessel', 'Sea'), e('4', 'person', 'Bob')]);
    expect(g[0][0]).toBe('person');
    expect(g[0][1].map((x) => x.label)).toEqual(['Bob', 'Zed', 'Amy']);
  });

  it('maps status and format', () => {
    expect(phaseOf('STORED')).toBe('queued');
    expect(phaseOf('PROCESSED')).toBe('done');
    expect(formatOf('application/pdf')).toBe('PDF');
    expect(formatOf('audio/x-custom')).toBe('X-CUSTOM');
  });
});

describe('reasonKey', () => {
  it('maps known codes and falls back to other', () => {
    expect(reasonKey('NO_TEXT').key).toBe('analysis.reasons.NO_TEXT');
    expect(reasonKey('TYPE_MISMATCH').key).toBe('analysis.reasons.TYPE_MISMATCH');
    expect(reasonKey('ME-UNAVAIL-0002')).toEqual({ key: 'analysis.reasons.other', code: 'ME-UNAVAIL-0002' });
  });
});
