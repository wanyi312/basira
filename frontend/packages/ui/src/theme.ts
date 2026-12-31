import { theme as antTheme, type ThemeConfig } from 'antd';

export type ThemeName = 'light' | 'tactical';

/**
 * 工作台深色主题，取自演示系统《前端视觉设计规范》的“战术指挥台 · 低亮”色板：
 * 青黑底色分三层、低饱和绿为唯一主色、文字压暗以减轻长时间值守的视觉疲劳；
 * 颜色只表达状态，不做装饰（不用渐变、发光和阴影），圆角收到 2px。
 */
export const TACTICAL_PALETTE = {
  canvas: '#04070a',
  surface1: '#080d12',
  surface2: '#0b1219',
  surface3: '#0f1a20',
  borderSubtle: '#16323a',
  border: '#1f4a52',
  borderStrong: '#2c626b',
  text: '#c9d5d3',
  textSecondary: '#98adab',
  textDisabled: '#6f8180',
  primary: '#4e9c74',
  primaryHover: '#5bb083',
  info: '#4a72ad',
  success: '#3f8f63',
  warning: '#b0822f',
  error: '#b8504f',
} as const;

const P = TACTICAL_PALETTE;

export const TACTICAL: ThemeConfig = {
  algorithm: antTheme.darkAlgorithm,
  token: {
    colorPrimary: P.primary,
    colorInfo: P.info,
    colorSuccess: P.success,
    colorWarning: P.warning,
    colorError: P.error,
    colorLink: P.primaryHover,
    colorBgBase: P.canvas,
    colorBgLayout: P.canvas,
    colorBgContainer: P.surface1,
    colorBgElevated: P.surface2,
    colorBorder: P.border,
    colorBorderSecondary: P.borderSubtle,
    colorSplit: P.borderSubtle,
    colorText: P.text,
    colorTextSecondary: P.textSecondary,
    colorTextTertiary: P.textDisabled,
    colorTextDisabled: P.textDisabled,
    colorTextBase: P.text,
    controlOutline: 'transparent',
    borderRadius: 2,
    borderRadiusLG: 2,
    borderRadiusSM: 2,
    boxShadow: 'none',
    boxShadowSecondary: `0 0 0 1px ${P.border}`,
    fontSize: 14,
    fontSizeSM: 12,
    fontSizeHeading4: 18,
  },
  components: {
    Layout: { bodyBg: P.canvas, headerBg: P.surface1, siderBg: P.surface1, lightSiderBg: P.surface1, headerHeight: 56, triggerBg: P.surface1, lightTriggerBg: P.surface1 },
    Menu: {
      itemBg: P.surface1,
      subMenuItemBg: P.surface1,
      itemColor: P.text,
      itemHoverBg: P.surface2,
      itemSelectedBg: P.surface3,
      itemSelectedColor: P.primaryHover,
      itemActiveBg: P.surface2,
      itemBorderRadius: 2,
      itemHeight: 36,
      itemMarginInline: 8,
      activeBarBorderWidth: 0,
    },
    Card: { headerBg: 'transparent', colorBorderSecondary: P.borderSubtle },
    Table: { headerBg: P.surface2, headerColor: P.textSecondary, rowHoverBg: P.surface2, borderColor: P.borderSubtle, headerSplitColor: P.borderSubtle },
    Tag: { defaultBg: P.surface2, defaultColor: P.textSecondary },
    Modal: { contentBg: P.surface2, headerBg: P.surface2, footerBg: P.surface2 },
    Drawer: { colorBgElevated: P.surface2 },
    Button: { primaryShadow: 'none', defaultShadow: 'none', dangerShadow: 'none' },
    Tabs: { inkBarColor: P.primary },
  },
};
