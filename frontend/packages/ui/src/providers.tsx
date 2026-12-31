import { ApiError } from '@basira/api';
import { initI18n, useLanguage } from '@basira/i18n';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { App as AntApp, ConfigProvider, theme as antTheme } from 'antd';
import arEG from 'antd/locale/ar_EG';
import enUS from 'antd/locale/en_US';
import zhCN from 'antd/locale/zh_CN';
import { useEffect, useState, type ReactNode } from 'react';
import { TACTICAL, type ThemeName } from './theme';
import './theme.css';

initI18n();

export function makeQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: {
        // 4xx 不重试（权限、不存在、参数错误重试也没用）
        retry: (count, err) => !(err instanceof ApiError && err.status >= 400 && err.status < 500) && count < 2,
        refetchOnWindowFocus: false,
        staleTime: 15_000,
      },
      mutations: { retry: false },
    },
  });
}

const ANT_LOCALES = { 'zh-CN': zhCN, en: enUS, ar: arEG } as const;

/** 字体自行部署（F7）；这里只声明字体族，字体文件由各应用的 public/fonts 提供。阿拉伯文行高大约 10%（4.3）。 */
const FONT: Record<string, string> = {
  'zh-CN': '"Inter", "Noto Sans SC", "PingFang SC", "Microsoft YaHei", system-ui, sans-serif',
  en: '"Inter", "Noto Sans SC", system-ui, sans-serif',
  ar: '"Noto Sans Arabic", "Noto Naskh Arabic", "Inter", system-ui, sans-serif',
};

/** 系统设置了“减少动态效果”时关闭组件动画。 */
function useReducedMotion(): boolean {
  const query = typeof window !== 'undefined' && window.matchMedia ? window.matchMedia('(prefers-reduced-motion: reduce)') : null;
  const [reduce, setReduce] = useState(!!query?.matches);
  useEffect(() => {
    if (!query) return;
    const on = () => setReduce(query.matches);
    query.addEventListener('change', on);
    return () => query.removeEventListener('change', on);
  }, [query]);
  return reduce;
}

function Themed({ name, children }: { name: ThemeName; children: ReactNode }) {
  const { lang, dir } = useLanguage();
  const motion = !useReducedMotion();
  const tactical = name === 'tactical';
  useEffect(() => {
    // 页面里少量自绘区域（代码块、图谱画布、水印、地图占位）通过 CSS 变量取色
    const root = document.documentElement;
    root.dataset.theme = name;
    root.style.colorScheme = tactical ? 'dark' : 'light';
  }, [name, tactical]);
  return (
    <ConfigProvider
      locale={ANT_LOCALES[lang]}
      direction={dir}
      theme={
        tactical
          ? { ...TACTICAL, token: { ...TACTICAL.token, motion, fontFamily: FONT[lang], lineHeight: lang === 'ar' ? 1.7 : 1.5715 } }
          : {
              algorithm: antTheme.defaultAlgorithm,
              token: {
                motion,
                fontFamily: FONT[lang],
                lineHeight: lang === 'ar' ? 1.7 : 1.5715,
                colorPrimary: '#1f5fbf',
                borderRadius: 4,
              },
            }
      }
    >
      <AntApp>{children}</AntApp>
    </ConfigProvider>
  );
}

/** theme：管理台用默认浅色；工作台用 tactical（深色值守风格，参照演示系统视觉规范）。 */
export function AppProviders({ client, theme = 'light', children }: { client: QueryClient; theme?: ThemeName; children: ReactNode }) {
  return (
    <QueryClientProvider client={client}>
      <Themed name={theme}>{children}</Themed>
    </QueryClientProvider>
  );
}
