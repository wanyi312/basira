import { describe, expect, it } from 'vitest';
import { basisDecision, needsReason, type BasisItem } from './components/BasisPicker';

const items: BasisItem[] = [
  { type: 'relation', id: 'R1', label: 'a', strength: 'weak', trusted: false, own: true },
  { type: 'relation', id: 'R2', label: 'b', strength: 'mid', trusted: false, own: true },
  { type: 'entity', id: 'E1', label: 'c', trusted: false, own: true },
];

describe('basis picker (decision 2, option C)', () => {
  it('needs a reason unless the relation is corroborated mid or above', () => {
    expect(needsReason(items[0])).toBe(true);
    expect(needsReason(items[1])).toBe(false);
    expect(needsReason({ type: 'relation', strength: 'strong' })).toBe(false);
    expect(needsReason(items[2])).toBe(true);
  });
  it('sends only ticked items, with trimmed reasons', () => {
    expect(basisDecision(items, {})).toEqual({ promote: [] });
    expect(basisDecision(items, { pick_R1: true, why_R1: '  电话核实  ', pick_R2: true, pick_E1: false })).toEqual({
      promote: [{ type: 'relation', id: 'R1', reason: '电话核实' }, { type: 'relation', id: 'R2' }],
    });
  });
});
