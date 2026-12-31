import { describe, expect, it } from 'vitest';
import { failingOutlets, matchingSourceIds, newsSources, outletKey, type NewsSource } from './news';

const src = (id: string, outlet: string | undefined, region: string, category: string, status = 'ONLINE', enabled = true): NewsSource => ({
  id, name: `name-${id}`, type: 'news', status, enabled, display: { outlet, region, category },
});

const ALL: NewsSource[] = [
  src('NEWS-BBC-WORLD', 'BBC News', 'Europe', 'World'),
  src('NEWS-BBC-BUSINESS', 'BBC News', 'Europe', 'Business', 'OFFLINE'),
  src('NEWS-ALJAZEERA', 'Al Jazeera', 'Middle East', 'General', 'DEGRADED'),
  src('NEWS-CGTN', undefined, 'Asia', 'World', 'OFFLINE', false),
  { id: 'AIS-1', name: 'AIS', type: 'ais', status: 'ONLINE' },
];

describe('media sources filter', () => {
  it('keeps only news sources and groups feeds by outlet', () => {
    const news = newsSources(ALL);
    expect(news.map((s) => s.id)).not.toContain('AIS-1');
    expect(matchingSourceIds(news, { outlet: 'BBC News' })).toEqual(['NEWS-BBC-BUSINESS', 'NEWS-BBC-WORLD']);
    expect(outletKey(news[3])).toBe('name-NEWS-CGTN');
  });

  it('combines outlet, region and category', () => {
    const news = newsSources(ALL);
    expect(matchingSourceIds(news, { category: 'World' })).toEqual(['NEWS-BBC-WORLD', 'NEWS-CGTN']);
    expect(matchingSourceIds(news, { region: 'Europe', category: 'World' })).toEqual(['NEWS-BBC-WORLD']);
    expect(matchingSourceIds(news, { outlet: 'Al Jazeera', region: 'Europe' })).toEqual([]);
    expect(matchingSourceIds(news, {})).toHaveLength(4);
  });

  it('reports failing outlets once and ignores disabled sources', () => {
    expect(failingOutlets(newsSources(ALL), outletKey)).toEqual(['BBC News', 'Al Jazeera']);
  });
});

describe('news stats', () => {
  it('counts healthy and failing enabled sources', async () => {
    const { sourceHealth } = await import('./news');
    const s = (status: string) => ({ id: status, name: status, type: 'news', status });
    expect(sourceHealth([s('ONLINE'), s('DELAYED'), s('OFFLINE'), s('DEGRADED'), s('UNKNOWN')])).toEqual({ total: 5, ok: 2, failing: 2 });
  });

  it('counts recent articles and marks a full page as a lower bound', async () => {
    const { newsCounts } = await import('./news');
    const now = new Date('2026-12-21T15:00:00');
    const at = (h: number, m = 0) => ({ captured_at: new Date(2026, 11, 21, h, m).toISOString() });
    const old = { captured_at: new Date(2026, 11, 20, 23).toISOString() };
    expect(newsCounts([at(14, 30), at(13), at(1), old], false, now)).toEqual({ today: '3', lastHour: '1' });
    expect(newsCounts([at(14, 30), at(13)], true, now)).toEqual({ today: '2+', lastHour: '1' });
    expect(newsCounts([], false, now)).toEqual({ today: '0', lastHour: '0' });
  });
});
