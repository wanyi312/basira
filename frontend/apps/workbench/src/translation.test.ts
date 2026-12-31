import { describe, expect, it } from 'vitest';
import { translationFor } from './translation';

describe('translationFor', () => {
  const seg = { translation: '舰队离港', translation_lang: 'zh', translations: { zh: '舰队离港', ar: 'الأسطول يغادر الميناء' } };

  it('picks the translation for the interface language', () => {
    expect(translationFor(seg, 'zh-CN', 'en')).toBe('舰队离港');
    expect(translationFor(seg, 'ar', 'en')).toBe('الأسطول يغادر الميناء');
  });

  it('shows nothing when the original is already in the interface language or no translation exists', () => {
    expect(translationFor(seg, 'en', 'en')).toBeNull();
    expect(translationFor({ translations: { en: 'Fleet' } }, 'zh', 'zh')).toBeNull();
    expect(translationFor({ translation: '旧译文', translation_lang: 'zh' }, 'ar', 'en')).toBeNull();
  });

  it('falls back to the single translation of older data', () => {
    expect(translationFor({ translation: '旧译文', translation_lang: 'zh' }, 'zh-CN', 'en')).toBe('旧译文');
  });
});
