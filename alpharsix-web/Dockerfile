# Multi-stage Dockerfile: Node 24 Vite 8 Vue 3 Build -> Nginx Alpine Offline Runtime

FROM node:24-alpine AS builder
WORKDIR /app

COPY package.json package-lock.json* ./
RUN if [ -f package-lock.json ]; then npm ci --no-audit --no-fund; else npm install --no-audit --no-fund; fi

COPY index.html tsconfig.json vite.config.ts vitest.config.ts ./
COPY src ./src
RUN npm run test && npm run build

FROM nginx:alpine AS runtime
ENV TZ=UTC

COPY --from=builder /app/dist /usr/share/nginx/html
COPY nginx.conf /etc/nginx/conf.d/default.conf

EXPOSE 8088
