import { describe, expect, it } from 'vitest';
import { resolvedEntities, type Entity, type ResolveHit } from './types';

describe('resolvedEntities', () => {
  it('取出 /graph/resolve 每一项中的实体，保持顺序', () => {
    const e = (id: string) => ({ id, org_id: 'ORG-1', type: 'person', label: id }) as unknown as Entity;
    const hits: ResolveHit[] = [
      { entity: e('ENT-2'), matched_keys: ['n:b'], identifier_match: false },
      { entity: e('ENT-1'), matched_keys: ['n:a'], identifier_match: false },
    ];
    expect(resolvedEntities(hits).map((x) => x.id)).toEqual(['ENT-2', 'ENT-1']);
  });

  it('空结果和缺少实体的项', () => {
    expect(resolvedEntities(undefined)).toEqual([]);
    expect(resolvedEntities([{ matched_keys: [], identifier_match: false } as unknown as ResolveHit])).toEqual([]);
  });
});
