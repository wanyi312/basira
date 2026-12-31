import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

// 开发时经本机网关访问后端（网关默认 8080）；生产环境由入口 Nginx 同源提供 /api。
const gateway = process.env.BASIRA_GATEWAY ?? 'http://localhost:8080';

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: { '/api': { target: gateway, changeOrigin: false, ws: true } },
  },
  build: {
    // 7.1：不在发布包中包含 source map（另行生成保存）
    sourcemap: false,
    chunkSizeWarningLimit: 1500,
    rollupOptions: {
      output: {
        manualChunks: {
          antd: ['antd', '@ant-design/icons'],
          graph: ['cytoscape'],
          map: ['maplibre-gl'],
        },
      },
    },
  },
});
