import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';
import { resolve } from 'path';

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': resolve(import.meta.dirname, 'src')
    }
  },
  server: {
    port: 5173,
    proxy: {
      '/api': { target: 'http://127.0.0.1:8089', changeOrigin: true },
      '/data': { target: 'http://127.0.0.1:8088', changeOrigin: true }
    }
  },
  build: {
    outDir: 'dist',
    sourcemap: false,
    chunkSizeWarningLimit: 1200,
    rolldownOptions: {
      output: {
        codeSplitting: {
          groups: [
            {
              name: 'vue-vendor',
              test: /node_modules[/\\](?:vue|@vue|vue-router|pinia)[/\\]/,
              priority: 30
            },
            {
              name: 'element-plus',
              test: /node_modules[/\\](?:element-plus|@element-plus)[/\\]/,
              priority: 20
            },
            {
              name: 'echarts',
              test: /node_modules[/\\](?:echarts|zrender)[/\\]/,
              priority: 20
            }
          ]
        }
      }
    }
  }
});
