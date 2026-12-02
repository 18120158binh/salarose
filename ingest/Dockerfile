# The data ingestion API (decision 0057). Build from the repo root: docker build -f ingest/Dockerfile .
# The build bundles the service and the shared modules it imports into one file, so the runtime stage
# holds Node and that file only.
FROM node:22-bookworm-slim AS build
WORKDIR /app
RUN corepack enable pnpm && corepack install --global pnpm@9.15.4
COPY pnpm-workspace.yaml pnpm-lock.yaml package.json ./
COPY studio/package.json ./studio/
COPY shared/package.json ./shared/
COPY ingest/package.json ./ingest/
RUN pnpm install --frozen-lockfile --filter ingest...
COPY shared ./shared
COPY ingest ./ingest
RUN pnpm --filter ingest test && pnpm --filter ingest typecheck && pnpm --filter ingest build

FROM node:22-bookworm-slim
WORKDIR /app
ENV NODE_ENV=production
COPY --from=build /app/ingest/dist/server.cjs ./server.cjs
USER node
EXPOSE 8080
ENV PORT=8080
CMD ["node", "server.cjs"]
