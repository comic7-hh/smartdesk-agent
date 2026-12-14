# ===== Stage 1: Vite Build =====
FROM node:24-bookworm-slim AS builder
WORKDIR /build

COPY package*.json ./
RUN npm config set registry https://registry.npmmirror.com && npm ci

COPY . .
RUN npm run build

# ===== Stage 2: Nginx SSE Reverse Proxy =====
FROM nginx:1.27-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=builder /build/dist /usr/share/nginx/html

EXPOSE 80
CMD ["nginx", "-g", "daemon off;"]
