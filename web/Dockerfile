FROM node:24-alpine AS build
# Override when the default npm registry is unreachable, e.g. --build-arg NPM_REGISTRY=https://registry.npmmirror.com
ARG NPM_REGISTRY=
WORKDIR /build/web
COPY web/package.json web/package-lock.json ./
RUN if [ -n "$NPM_REGISTRY" ]; then npm config set registry "$NPM_REGISTRY"; fi \
    && npm ci
# Two panels import JSON from fixtures/ at the repository root.
COPY fixtures/ /build/fixtures/
COPY web/ ./
RUN npm run build

FROM nginx:1.27-alpine
COPY --from=build /build/web/dist /usr/share/nginx/html
COPY web/nginx.conf /etc/nginx/conf.d/default.conf
EXPOSE 80
