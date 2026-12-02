import { ROUTES } from "./routes";
import { createIngestServer } from "./server";

const port = Number(process.env.PORT ?? "8080");
if (!Number.isInteger(port) || port <= 0 || port > 65535) {
  console.error(`ingest: PORT must be a TCP port, got ${process.env.PORT}`);
  process.exit(1);
}

const server = createIngestServer(ROUTES);
server.listen(port, () => console.log(`ingest: listening on ${port}`));

// Kubernetes sends SIGTERM when it replaces a pod. Stop taking connections, finish the requests in flight,
// then exit, so a rollout loses no request that reached this pod.
process.on("SIGTERM", () => {
  console.log("ingest: SIGTERM, draining");
  server.close(() => process.exit(0));
  server.closeIdleConnections();
});
