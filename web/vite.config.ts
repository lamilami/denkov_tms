import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// Локално: http://localhost:5173, /api отива към backend-а (bootRun, профил local) на 8080.
// В продукция Caddy сервира dist/ и препраща /api към backend.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': { target: 'http://localhost:8080', changeOrigin: false },
    },
  },
  build: { outDir: 'dist', sourcemap: false },
})
