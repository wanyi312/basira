import { initI18n } from '@basira/i18n';
import '@testing-library/jest-dom/vitest';

// jsdom 没有 matchMedia（Ant Design 的响应式组件需要）
if (!window.matchMedia) {
  window.matchMedia = (query: string) =>
    ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    }) as MediaQueryList;
}
if (!(globalThis as { ResizeObserver?: unknown }).ResizeObserver) {
  (globalThis as { ResizeObserver?: unknown }).ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  };
}

// 测试按中文界面断言文案（在各模块初始化前固定语言）
initI18n('zh-CN');
