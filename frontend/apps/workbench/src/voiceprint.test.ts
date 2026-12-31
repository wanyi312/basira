import { canEnroll, duration, enrolledFrom, speakerColor, speakerNames, type Speaker, type Voiceprint } from './voiceprint';

describe('voiceprint', () => {
  it('时长格式', () => {
    expect(duration(null)).toBe('—');
    expect(duration(8500)).toBe('0:09');
    expect(duration(125000)).toBe('2:05');
  });
  it('登记需要足够的语音', () => {
    expect(canEnroll({ id: 'a', label: 'S1', total_ms: 4000, segment_count: 1, candidates: [] })).toBe(false);
    expect(canEnroll({ id: 'a', label: 'S1', total_ms: 8500, segment_count: 2, candidates: [] })).toBe(true);
  });

  it('只有仍有效的确认才替换说话人标签', () => {
    const id = (current: boolean) => ({ id: 'SPI-1', entity_id: 'ENT-V', entity_label: 'viper', reason: 'r', confirmed_by: 'A', confirmed_at: '2026-12-23T00:00:00Z', current });
    const sp: Speaker[] = [
      { id: '1', label: 'S1', total_ms: 1, segment_count: 1, candidates: [], identity: null },
      { id: '2', label: 'S2', total_ms: 1, segment_count: 1, candidates: [], identity: id(true) },
      { id: '3', label: 'S3', total_ms: 1, segment_count: 1, candidates: [], identity: id(false) },
    ];
    const names = speakerNames(sp);
    expect(names.get('S2')).toBe('viper');
    expect(names.has('S1')).toBe(false);
    expect(names.has('S3')).toBe(false);
    expect(speakerNames(undefined).size).toBe(0);
  });

  it('找出从本条录音某个说话人登记的有效声纹', () => {
    const vp = (id: string, asset: string, label: string, status: 'ACTIVE' | 'REVOKED') =>
      ({ id, status, label: 'viper', sample: { asset_id: asset, speaker_label: label, segments: [] } }) as unknown as Voiceprint;
    const all = [vp('a', 'AST-1', 'S2', 'ACTIVE'), vp('b', 'AST-1', 'S2', 'REVOKED'), vp('c', 'AST-1', 'S1', 'ACTIVE'), vp('d', 'AST-2', 'S2', 'ACTIVE')];
    expect(enrolledFrom(all, 'AST-1', 'S2').map((v) => v.id)).toEqual(['a']);
    expect(enrolledFrom(undefined, 'AST-1', 'S2')).toEqual([]);
  });

  it('gives each speaker a stable, distinct color', () => {
    expect(speakerColor('S1')).toBe('blue');
    expect(speakerColor('S2')).toBe('green');
    expect(speakerColor('S11')).toBe('blue');
    expect(speakerColor('ENROLL')).toBe(speakerColor('ENROLL'));
    expect(speakerColor(null)).toBeUndefined();
  });
});
