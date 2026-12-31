# Multi-arch SPA build served by an unprivileged nginx edge (no authentication decisions).
FROM node:24-alpine@sha256:deb5d6677935319519001805859a80efb24b45a7e9e291f574809f3b938eba6f AS build
WORKDIR /src
COPY package.json package-lock.json tsconfig.base.json ./
COPY packages/api-client/package.json packages/api-client/package.json
COPY apps/web/package.json apps/web/package.json
RUN npm ci --no-audit --no-fund
COPY packages packages
COPY apps apps
RUN npm run build

FROM nginxinc/nginx-unprivileged:1.31.7-alpine@sha256:b5047b9b76845eac124358373c6852377c52e4b05834a47647e955dd91cb8f1e
# Base digest stays pinned; apk upgrade applies Alpine and nginx.org security fixes released since then.
USER root
RUN apk upgrade --no-cache
COPY --from=build /src/apps/web/dist /usr/share/nginx/html
COPY infra/edge/default.conf /etc/nginx/templates/default.conf.template
COPY infra/edge/security-headers.conf /etc/nginx/snippets/security-headers.conf
USER 101
EXPOSE 8080
