import { describe, expect, it } from 'vitest';
import { toDraftResult } from './components/DraftModal';
import { contextOf, refLink, splitAnswer } from './copilot';

describe('splitAnswer', () => {
  it('每句取出引用编号，没有引用的句子标为无来源', () => {
    expect(splitAnswer('Ever Given arrived at Tartus [S1]. It may leave soon.')).toEqual([
      { text: 'Ever Given arrived at Tartus.', cites: ['S1'], unsourced: false },
      { text: 'It may leave soon.', cites: [], unsourced: true },
    ]);
    expect(splitAnswer('船已靠港[S2][S3]。原因不明。')).toEqual([
      { text: '船已靠港。', cites: ['S2', 'S3'], unsourced: false },
      { text: '原因不明。', cites: [], unsourced: true },
    ]);
    expect(splitAnswer('السفينة في الميناء [S1]؟')[0]).toMatchObject({ cites: ['S1'], unsourced: false });
  });

  it('句末之后的引用归入前一句', () => {
    expect(splitAnswer('A happened. [S4] B happened [S5].')).toEqual([
      { text: 'A happened.', cites: ['S4'], unsourced: false },
      { text: 'B happened.', cites: ['S5'], unsourced: false },
    ]);
  });
});

describe('links', () => {
  it('资料跳到素材段落或图谱对象', () => {
    expect(refLink({ id: 'S1', type: 'segment', asset_id: 'A1', segment_id: 'SEG 1' })).toBe('/assets/A1?segment=SEG%201');
    expect(refLink({ id: 'S2', type: 'entity', object_id: 'E1' })).toBe('/entities/E1');
    expect(refLink({ id: 'S3', type: 'kb', document_id: 'KB-1', chunk_id: 'KBC-1' })).toBe('/knowledge?doc=KB-1');
    expect(refLink({ id: 'S3', type: 'relation', object_id: 'R1' })).toBe('/graph?relation=R1');
  });

  it('当前页面的对象作为上下文', () => {
    expect(contextOf('/entities/ENT-1')).toEqual({ type: 'entity', id: 'ENT-1' });
    expect(contextOf('/assessments/ASM-9')).toEqual({ type: 'assessment', id: 'ASM-9' });
    expect(contextOf('/reports/RPT-1')).toBeNull();
  });
});

describe('toDraftResult', () => {
  it('保留引用标注和用到的资料，图谱对象加入报告引用（评审 Z40）', () => {
    expect(
      toDraftResult('The vessel [S1] called at Tartus [S2]. Done [S1].', [
        { id: 'S1', type: 'entity', object_id: 'ENT-1' },
        { id: 'S2', type: 'segment', asset_id: 'A1', segment_id: 'SG' },
        { id: 'S3', type: 'entity', object_id: 'ENT-3' },
      ], 'CPT-1'),
    ).toEqual({
      text: 'The vessel [S1] called at Tartus [S2]. Done [S1].',
      refs: [{ type: 'entity', id: 'ENT-1' }, { type: 'entity', id: 'ENT-3' }],
      citations: [
        { label: 'S1', type: 'entity', object_id: 'ENT-1' },
        { label: 'S2', type: 'segment', asset_id: 'A1', segment_id: 'SG' },
      ],
      turn_id: 'CPT-1',
      unsupported: false,
    });
  });
  it('没有引用的初稿标为无依据', () => {
    expect(toDraftResult('No sources here.', []).unsupported).toBe(true);
  });
});
