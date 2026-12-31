# 前端（工作台、管理台）镜像。构建阶段固定在构建机自己的架构上运行（$BUILDPLATFORM，产物是与架构无关的静态文件），
# 运行阶段用多架构的 nginx-unprivileged，所以只需要一次 npm 构建就能出 amd64 + arm64 两个镜像。
# docker buildx build --platform linux/amd64,linux/arm64 --build-arg APP=workbench \
#   --build-context web=deploy/images/web -f deploy/images/web/Dockerfile frontend
ARG NODE_IMAGE=node:22-bookworm-slim
ARG NGINX_IMAGE=nginxinc/nginx-unprivileged:1.28-alpine
FROM --platform=$BUILDPLATFORM ${NODE_IMAGE} AS build
ARG APP
# 可选：npm 镜像站（如 https://registry.npmmirror.com），锁文件中的 registry.npmjs.org 地址会被替换
ARG NPM_REGISTRY=
WORKDIR /src
COPY package.json package-lock.json ./
COPY packages packages
COPY apps apps
COPY scripts scripts
COPY tsconfig.json vitest.config.ts ./
RUN if [ -n "$NPM_REGISTRY" ]; then npm config set registry "$NPM_REGISTRY"; fi \
 && npm ci --no-audit --no-fund \
 && npm run check:i18n && npm run typecheck \
 && npm run build -w @basira/${APP} \
 && find apps/${APP}/dist -name '*.map' -delete

FROM ${NGINX_IMAGE}
ARG APP
COPY --from=build /src/apps/${APP}/dist /usr/share/nginx/html
COPY --from=web nginx.conf /etc/nginx/conf.d/default.conf
EXPOSE 8080
