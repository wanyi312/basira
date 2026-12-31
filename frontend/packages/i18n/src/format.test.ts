import { formatCoord, formatDateTime, formatNumber, nameOf } from './format';

describe('format', () => {
  it('阿拉伯语界面默认使用西方数字和公历', () => {
    const s = formatDateTime('2026-03-05T08:09:00Z', { lang: 'ar', timeZone: 'UTC' });
    expect(s).toMatch(/2026/);
    expect(s).toMatch(/08:09/);
    expect(s).not.toMatch(/[٠-٩]/);
    expect(formatNumber(1234.5, { lang: 'ar' })).not.toMatch(/[٠-٩]/);
  });

  it('偏好为阿拉伯-印度数字时数量改变，坐标仍为西方数字', () => {
    expect(formatNumber(12, { lang: 'ar', numerals: 'arab' })).toMatch(/[٠-٩]/);
    expect(formatCoord(24.123456, 54.5, 'decimal')).toBe('24.12346, 54.50000');
  });

  it('按用户时区显示', () => {
    expect(formatDateTime('2026-03-05T23:30:00Z', { lang: 'en', timeZone: 'Asia/Shanghai' })).toMatch(/03\/06\/2026|2026/);
    expect(formatDateTime('2026-03-05T23:30:00Z', { lang: 'zh-CN', timeZone: 'Asia/Shanghai' })).toMatch(/07:30/);
  });

  it('度分秒', () => {
    expect(formatCoord(-33.5, 151.25, 'dms')).toBe('33°30′00.0″S 151°15′00.0″E');
  });

  it('本体名称回退顺序', () => {
    expect(nameOf({ zh: '船舶', en: 'Vessel' }, 'ar', 'vessel')).toBe('Vessel');
    expect(nameOf({ zh: '船舶' }, 'ar', 'vessel')).toBe('船舶');
    expect(nameOf({}, 'zh-CN', 'vessel')).toBe('vessel');
    expect(nameOf({ zh: '船舶', en: 'Vessel' }, 'zh-CN', 'vessel')).toBe('船舶');
  });
});
