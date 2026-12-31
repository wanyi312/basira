import i18next from 'i18next';
import ICU from 'i18next-icu';
import { initReactI18next, useTranslation } from 'react-i18next';
import { create } from 'zustand';

export * from './format';

/** 界面语言（《前端详细设计》4.1）。 */
export const LANGUAGES = [
  { code: 'zh-CN', label: '中文', dir: 'ltr' },
  { code: 'en', label: 'English', dir: 'ltr' },
  { code: 'ar', label: 'العربية', dir: 'rtl' },
] as const;
export type Language = (typeof LANGUAGES)[number]['code'];
export const NAMESPACES = ['common', 'auth', 'errors', 'wb', 'admin'] as const;

const STORAGE_KEY = 'basira.lang';

const files = import.meta.glob('./locales/*/*.json', { eager: true, import: 'default' }) as Record<string, Record<string, unknown>>;

export function resources(): Record<string, Record<string, Record<string, unknown>>> {
  const out: Record<string, Record<string, Record<string, unknown>>> = {};
  for (const [path, content] of Object.entries(files)) {
    const m = /\.\/locales\/([^/]+)\/([^/]+)\.json$/.exec(path);
    if (!m) continue;
    (out[m[1]] ??= {})[m[2]] = content;
  }
  return out;
}

export function isLanguage(v: unknown): v is Language {
  return LANGUAGES.some((l) => l.code === v);
}

export function directionOf(lang: string): 'ltr' | 'rtl' {
  return lang === 'ar' ? 'rtl' : 'ltr';
}

function initialLanguage(): Language {
  try {
    const saved = localStorage.getItem(STORAGE_KEY);
    if (isLanguage(saved)) return saved;
  } catch {
    /* localStorage 不可用 */
  }
  const nav = typeof navigator !== 'undefined' ? navigator.language : 'zh-CN';
  if (nav.startsWith('ar')) return 'ar';
  if (nav.startsWith('en')) return 'en';
  return 'zh-CN';
}

function applyDocument(lang: string): void {
  if (typeof document === 'undefined') return;
  document.documentElement.lang = lang;
  document.documentElement.dir = directionOf(lang);
}

let initialized = false;

export function initI18n(lang?: Language): typeof i18next {
  if (initialized) return i18next;
  initialized = true;
  const lng = lang ?? initialLanguage();
  void i18next
    .use(ICU)
    .use(initReactI18next)
    .init({
      resources: resources(),
      lng,
      fallbackLng: false,
      ns: [...NAMESPACES],
      defaultNS: 'common',
      interpolation: { escapeValue: false },
      returnNull: false,
      initImmediate: false,
    });
  applyDocument(lng);
  return i18next;
}

/** 切换语言：设置 <html lang dir>，不刷新页面。登录前的选择保存在 localStorage（只保存语言）。 */
export async function setLanguage(lang: Language): Promise<void> {
  await i18next.changeLanguage(lang);
  applyDocument(lang);
  try {
    localStorage.setItem(STORAGE_KEY, lang);
  } catch {
    /* ignore */
  }
}

export function currentLanguage(): Language {
  const l = i18next.language;
  return isLanguage(l) ? l : 'zh-CN';
}

export function useLanguage(): { lang: Language; dir: 'ltr' | 'rtl' } {
  const { i18n } = useTranslation();
  const lang = isLanguage(i18n.language) ? i18n.language : 'zh-CN';
  return { lang, dir: directionOf(lang) };
}

/** 显示偏好（时区、数字、坐标）。只是显示方式，保存在本机。 */
export interface DisplayPrefs {
  timeZone: string | null;
  numerals: 'latn' | 'arab';
  coords: 'decimal' | 'dms';
}

const PREFS_KEY = 'basira.display';

function loadPrefs(): DisplayPrefs {
  const d: DisplayPrefs = { timeZone: null, numerals: 'latn', coords: 'decimal' };
  try {
    return { ...d, ...(JSON.parse(localStorage.getItem(PREFS_KEY) ?? '{}') as Partial<DisplayPrefs>) };
  } catch {
    return d;
  }
}

export const usePrefs = create<DisplayPrefs & { set(p: Partial<DisplayPrefs>): void }>((set, get) => ({
  ...loadPrefs(),
  set(p) {
    set(p);
    const { timeZone, numerals, coords } = { ...get(), ...p };
    try {
      localStorage.setItem(PREFS_KEY, JSON.stringify({ timeZone, numerals, coords }));
    } catch {
      /* ignore */
    }
  },
}));

export { i18next, useTranslation };
