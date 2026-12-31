import { useTranslation } from 'react-i18next';

/** 带译文的对象：多语言译文 translations（{语言: 译文}），以及兼容旧数据的主译文 translation / translation_lang。 */
export interface Translatable {
  translation?: string | null;
  translation_lang?: string | null;
  translations?: Record<string, string> | null;
}

/** 语言代码的主语言部分：zh-CN → zh。 */
export const baseLang = (l?: string | null) => (l ?? '').toLowerCase().split(/[-_]/)[0];

/** 当前界面语言（zh、en、ar）。 */
export function useUiLang(): string {
  const { i18n } = useTranslation();
  return baseLang(i18n.language);
}

/**
 * 界面语言对应的译文。原文就是界面语言、或没有这种语言的译文时返回 null。
 * 处理流水线同时生成中文、英文、阿拉伯文译文（跳过原文语种），切换界面语言即切换译文。
 */
export function translationFor(x: Translatable | null | undefined, ui: string, sourceLang?: string | null): string | null {
  if (!x) return null;
  const u = baseLang(ui);
  if (sourceLang && baseLang(sourceLang) === u) return null;
  const t = x.translations?.[u];
  if (t) return t;
  return x.translation && baseLang(x.translation_lang) === u ? x.translation : null;
}
