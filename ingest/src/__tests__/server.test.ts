import assert from "node:assert/strict";
import { request } from "node:http";
import { test } from "node:test";
import { readCapped } from "shared/ingestion/sourceKeyAuth";
import type { Route } from "../routes";
import { serveForFile } from "./helpers";

const routes: Route[] = [
  {
    path: "/v1/echo",
    methods: {
      POST: async (req) =>
        Response.json(
          { body: await req.text(), auth: req.headers.get("authorization"), path: new URL(req.url).pathname },
          { status: 201, headers: { "x-from-handler": "yes" } },
        ),
    },
  },
  {
    path: "/v1/items/:item_id",
    methods: { GET: async (_req, params) => Response.json({ id: params.item_id }) },
  },
  {
    path: "/v1/capped",
    methods: {
      POST: async (req) => {
        const text = await readCapped(req, 1024);
        return text === null ? Response.json({ error: "too large" }, { status: 413 }) : Response.json({ bytes: text.length });
      },
    },
  },
  { path: "/v1/throws", methods: { POST: async () => Promise.reject(new Error("boom")) } },
];

const ingest = serveForFile(routes);

test("health answers 200 ok", async () => {
  const res = await fetch(`${ingest.url()}/healthz`);
  assert.equal(res.status, 200);
  assert.equal(await res.text(), "ok");
});

test("the handler gets the body, headers, and path, and its status, headers, and body reach the client", async () => {
  const res = await fetch(`${ingest.url()}/v1/echo`, { method: "POST", body: '{"a":1}', headers: { authorization: "Bearer k" } });
  assert.equal(res.status, 201);
  assert.equal(res.headers.get("x-from-handler"), "yes");
  assert.match(res.headers.get("content-type") ?? "", /application\/json/);
  assert.deepEqual(await res.json(), { body: '{"a":1}', auth: "Bearer k", path: "/v1/echo" });
});

test("a trailing slash matches the route", async () => {
  const res = await fetch(`${ingest.url()}/v1/echo/`, { method: "POST", body: "x" });
  assert.equal(res.status, 201);
});

test("a path param is percent-decoded", async () => {
  const res = await fetch(`${ingest.url()}/v1/items/a%20b`);
  assert.deepEqual(await res.json(), { id: "a b" });
});

test("an unknown path, or a param that is not valid percent-encoding, is 404", async () => {
  for (const path of ["/v1/nope", "/v1/items/%E0%A4%A", "/v1/items/a/b", "/"]) {
    const res = await fetch(`${ingest.url()}${path}`);
    assert.equal(res.status, 404, path);
    assert.deepEqual(await res.json(), { error: "Not found." });
  }
});

test("a method the route does not serve is 405 with Allow", async () => {
  const res = await fetch(`${ingest.url()}/v1/echo`);
  assert.equal(res.status, 405);
  assert.equal(res.headers.get("allow"), "POST, OPTIONS");
});

test("OPTIONS is 204 with Allow, and a GET route also allows HEAD", async () => {
  const res = await fetch(`${ingest.url()}/v1/items/1`, { method: "OPTIONS" });
  assert.equal(res.status, 204);
  assert.equal(res.headers.get("allow"), "GET, HEAD, OPTIONS");
});

test("HEAD on a GET route answers the GET's status and headers with no body", async () => {
  const res = await fetch(`${ingest.url()}/v1/items/1`, { method: "HEAD" });
  assert.equal(res.status, 200);
  assert.equal(await res.text(), "");
});

test("a handler that throws is 500, and the server keeps serving", async () => {
  const res = await fetch(`${ingest.url()}/v1/throws`, { method: "POST", body: "x" });
  assert.equal(res.status, 500);
  assert.deepEqual(await res.json(), { error: "The service failed. Try again." });
  assert.equal((await fetch(`${ingest.url()}/healthz`)).status, 200);
});

test("the body cap holds on a chunked body with no content-length", async () => {
  const status = await new Promise<number>((resolve, reject) => {
    const req = request(`${ingest.url()}/v1/capped`, { method: "POST" }, (res) => {
      res.resume();
      resolve(res.statusCode ?? 0);
    });
    req.on("error", reject);
    for (let i = 0; i < 8; i++) req.write(Buffer.alloc(256, "a"));
    req.end();
  });
  assert.equal(status, 413);
});

test("a chunked body under the cap reaches the handler whole", async () => {
  const res = await fetch(`${ingest.url()}/v1/capped`, {
    method: "POST",
    body: new Blob(["a".repeat(300), "b".repeat(300)]).stream(),
    duplex: "half",
  } as RequestInit);
  assert.deepEqual(await res.json(), { bytes: 600 });
});
