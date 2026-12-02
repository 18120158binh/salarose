import type { AddressInfo } from "node:net";
import { after, before } from "node:test";
import type { Route } from "../routes";
import { createIngestServer } from "../server";

/** Serves `routes` on a free loopback port for the test file. Read the base URL from `url()` inside a test. */
export function serveForFile(routes: readonly Route[]): { url: () => string } {
  const server = createIngestServer(routes);
  let base = "";
  before(async () => {
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  });
  after(() => new Promise<void>((resolve) => server.close(() => resolve())));
  return { url: () => base };
}
