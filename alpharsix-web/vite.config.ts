import http from 'http';
import https from 'https';
import type { IncomingMessage, ServerResponse } from 'http';
import { defineConfig, type Plugin } from 'vite';
import vue from '@vitejs/plugin-vue';
import { resolve } from 'path';

interface ProxyRoute {
  prefix: string;
  target: string;
  label: string;
  envelope: boolean;
}

const OFFLINE_COOLDOWN_MS = 5_000;

function writeOfflineResponse(res: ServerResponse, route: ProxyRoute): void {
  if (res.headersSent || res.writableEnded) return;
  const payload = route.envelope
    ? {
        code: 503,
        timestamp: Date.now(),
        message: `${route.label}未启动（${route.target}），当前为离线前端预览模式`,
        data: null
      }
    : {
        error: `${route.label}未启动（${route.target}）`
      };
  const body = JSON.stringify(payload);
  res.writeHead(503, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': Buffer.byteLength(body)
  });
  res.end(body);
}

function resilientDevProxyPlugin(routes: ProxyRoute[]): Plugin {
  const offlineUntil = new Map<string, number>();

  return {
    name: 'alpharsix-resilient-dev-proxy',
    configureServer(server) {
      server.middlewares.use((req: IncomingMessage, res: ServerResponse, next) => {
        const reqUrl = req.url || '/';
        const route = routes.find(
          (r) => reqUrl === r.prefix || reqUrl.startsWith(`${r.prefix}/`) || reqUrl.startsWith(`${r.prefix}?`)
        );
        if (!route) {
          next();
          return;
        }

        const now = Date.now();
        if ((offlineUntil.get(route.target) ?? 0) > now) {
          writeOfflineResponse(res, route);
          return;
        }

        const targetUrl = new URL(route.target);
        const isHttps = targetUrl.protocol === 'https:';
        const transport = isHttps ? https : http;
        const headers: http.OutgoingHttpHeaders = { ...req.headers, host: targetUrl.host };

        const proxyReq = transport.request(
          {
            protocol: targetUrl.protocol,
            hostname: targetUrl.hostname,
            port: targetUrl.port || (isHttps ? 443 : 80),
            method: req.method,
            path: reqUrl,
            headers
          },
          (proxyRes) => {
            offlineUntil.delete(route.target);
            if (!res.headersSent) {
              res.writeHead(proxyRes.statusCode ?? 502, proxyRes.headers);
              res.flushHeaders?.();
            }
            proxyRes.pipe(res);
          }
        );

        proxyReq.on('error', () => {
          req.unpipe(proxyReq);
          offlineUntil.set(route.target, Date.now() + OFFLINE_COOLDOWN_MS);
          writeOfflineResponse(res, route);
        });

        req.on('error', () => {
          proxyReq.destroy();
        });

        res.on('close', () => {
          if (!res.writableEnded) {
            proxyReq.destroy();
          }
        });

        req.pipe(proxyReq);
      });
    }
  };
}

export default defineConfig({
  plugins: [
    vue(),
    resilientDevProxyPlugin([
      {
        prefix: '/api',
        target: process.env.ALPHARSIX_API_TARGET || 'http://127.0.0.1:8089',
        label: '后端控制面服务',
        envelope: true
      },
      {
        prefix: '/data',
        target: process.env.ALPHARSIX_DATA_TARGET || 'http://127.0.0.1:8088',
        label: '行情快照发布服务',
        envelope: false
      }
    ])
  ],
  resolve: {
    alias: {
      '@': resolve(import.meta.dirname, 'src')
    }
  },
  server: {
    host: '0.0.0.0',
    port: 3000,
    allowedHosts: true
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
