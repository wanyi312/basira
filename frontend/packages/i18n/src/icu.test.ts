import { i18next, initI18n } from './index';

describe('ICU 消息格式', () => {
  it('插值', () => {
    initI18n('zh-CN');
    expect(i18next.t('errors:trace', { id: 'X1' })).toBe('追踪号 X1');
    expect(i18next.t('common:idle.body', { seconds: 5, lng: 'en' })).toContain('5 seconds');
  });

  it('阿拉伯语复数规则可用（6 种形式）', () => {
    i18next.addResource('ar', 'common', 'testPlural', '{n, plural, zero {لا شيء} one {واحد} two {اثنان} few {قليل} many {كثير} other {أخرى}}');
    const f = (n: number) => i18next.t('common:testPlural', { n, lng: 'ar' });
    expect([0, 1, 2, 3, 11, 100].map(f)).toEqual(['لا شيء', 'واحد', 'اثنان', 'قليل', 'كثير', 'أخرى']);
  });
});

describe('管理台文案', () => {
  it('字面花括号按 ICU 转义后原样显示', () => {
    initI18n('zh-CN');
    expect(i18next.t('admin:ntfTemplates.sub')).toContain('{name}');
    expect(i18next.t('admin:processes.node', { n: 2 })).toBe('第 2 步');
    expect(i18next.t('admin:providers.f.extraHint')).toContain('{"thinking": {"type": "disabled"}}');
    expect(i18next.t('admin:providers.f.templateInvalid')).toBe('模板中必须包含 {text}。');
    expect(i18next.t('admin:providers.f.extraReserved', { keys: 'model', lng: 'en' })).toContain(': model');
  });
});

describe('占位符写法', () => {
  it('文案中没有 i18next 默认的双花括号占位符（本项目用 ICU 格式 {name}，双花括号会原样显示）', async () => {
    const { readdirSync, readFileSync } = await import('node:fs');
    const { join } = await import('node:path');
    const dir = join(__dirname, 'locales');
    const bad: string[] = [];
    for (const lng of readdirSync(dir)) {
      for (const f of readdirSync(join(dir, lng))) {
        const walk = (v: unknown, path: string): void => {
          if (typeof v === 'string') {
            if (/\{\{\s*\w+\s*\}\}/.test(v)) bad.push(`${lng}/${f}:${path}`);
          } else if (v && typeof v === 'object') {
            for (const [k, x] of Object.entries(v)) walk(x, path ? `${path}.${k}` : k);
          }
        };
        walk(JSON.parse(readFileSync(join(dir, lng, f), 'utf8')), '');
      }
    }
    expect(bad).toEqual([]);
  });

  it('态势地图状态栏的计数正常替换', () => {
    initI18n('zh-CN');
    expect(i18next.t('wb:situation.feedCount', { count: 134 })).toBe('公开目标 134');
    expect(i18next.t('wb:situation.feedCount', { count: 5, lng: 'en' })).toBe('5 public objects');
  });
});
