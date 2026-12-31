import { formatDateTime, formatNumber, useLanguage, usePrefs } from '@basira/i18n';

export function useFormat() {
  const { lang } = useLanguage();
  const { timeZone, numerals, coords } = usePrefs();
  const o = { lang, timeZone, numerals };
  return {
    dateTime: (iso?: string | null, seconds = false) => formatDateTime(iso, o, seconds),
    number: (n?: number | null, digits?: number) => formatNumber(n, o, digits),
    coords,
    lang,
  };
}

export function DateTime({ value, seconds }: { value?: string | null; seconds?: boolean }) {
  const f = useFormat();
  if (!value) return <span>—</span>;
  return <time dateTime={value}>{f.dateTime(value, seconds)}</time>;
}
