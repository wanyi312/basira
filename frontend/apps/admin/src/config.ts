/** 工作台的源（代管时打开）。生产构建需设置 VITE_WORKBENCH_ORIGIN；未设置时不提供“进入”。 */
export const WORKBENCH_ORIGIN: string | undefined =
  import.meta.env.VITE_WORKBENCH_ORIGIN ?? (import.meta.env.DEV ? 'http://localhost:5173' : undefined);
