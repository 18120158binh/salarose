import assert from "node:assert/strict";
import { test } from "node:test";
import { ROUTES } from "../routes";
import { serveForFile } from "./helpers";

const ingest = serveForFile(ROUTES);

// Each route runs its real handler, which checks the source key before anything else (DIA-FR-41: the same
// routes and checks as studio served). With no key, none of them reaches Postgres, Kafka, or S3.
const SERVED: [string, string][] = [
  ["POST", "/v1/events"],
  ["POST", "/v1/business-events"],
  ["POST", "/v1/imports"],
  ["GET", "/v1/imports/7d3c1e0a-2f4b-4c8e-9a51-0b6f2d8e4c11"],
  ["POST", "/v1/imports/7d3c1e0a-2f4b-4c8e-9a51-0b6f2d8e4c11/complete"],
  ["POST", "/v1/records/orders"],
];

for (const [method, path] of SERVED) {
  test(`${method} ${path} without a source key is 401`, async () => {
    const res = await fetch(`${ingest.url()}${path}`, { method, body: method === "POST" ? "{}" : undefined });
    assert.equal(res.status, 401);
    assert.deepEqual(await res.json(), { error: "A valid source key is required." });
  });
}

test("the service serves exactly the six /v1 routes of decision 0057", () => {
  const served = ROUTES.flatMap((route) => Object.keys(route.methods).map((method) => `${method} ${route.path}`)).sort();
  assert.deepEqual(served, [
    "GET /v1/imports/:run_id",
    "POST /v1/business-events",
    "POST /v1/events",
    "POST /v1/imports",
    "POST /v1/imports/:run_id/complete",
    "POST /v1/records/:record_type",
  ]);
});

test("GET on an event route is 405, as only POST is served", async () => {
  const res = await fetch(`${ingest.url()}/v1/events`);
  assert.equal(res.status, 405);
  assert.equal(res.headers.get("allow"), "POST, OPTIONS");
});
