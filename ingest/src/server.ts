import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { Readable } from "node:stream";
import { matchRoute, type Method, type Route } from "./routes";

/** An HTTP server that answers `GET /healthz` and serves `routes` through their Web Request handlers. */
export function createIngestServer(routes: readonly Route[]): Server {
  return createServer((req, res) => {
    void serve(routes, req, res).catch((error: unknown) => {
      console.error("ingest: the response could not be written:", error);
      res.destroy();
    });
  });
}

async function serve(routes: readonly Route[], req: IncomingMessage, res: ServerResponse): Promise<void> {
  const url = new URL(req.url ?? "/", "http://ingest.invalid");
  const method = req.method ?? "GET";

  if (url.pathname === "/healthz") return send(res, new Response("ok"), method === "HEAD");

  const match = matchRoute(routes, url.pathname);
  if (!match) return send(res, Response.json({ error: "Not found." }, { status: 404 }), method === "HEAD");

  const allowed = Object.keys(match.route.methods) as Method[];
  const allow = [...allowed, ...(allowed.includes("GET") ? ["HEAD"] : []), "OPTIONS"].join(", ");
  if (method === "OPTIONS") return send(res, new Response(null, { status: 204, headers: { allow } }), false);

  const handler = match.route.methods[(method === "HEAD" ? "GET" : method) as Method];
  if (!handler) {
    return send(res, Response.json({ error: "Method not allowed." }, { status: 405, headers: { allow } }), method === "HEAD");
  }

  let response: Response;
  try {
    response = await handler(toRequest(req, url, method), match.params);
  } catch (error) {
    console.error(`ingest: ${method} ${url.pathname} failed:`, error);
    response = Response.json({ error: "The service failed. Try again." }, { status: 500 });
  }
  return send(res, response, method === "HEAD");
}

function toRequest(req: IncomingMessage, url: URL, method: string): Request {
  const headers = new Headers();
  for (const [name, value] of Object.entries(req.headers)) {
    if (Array.isArray(value)) for (const item of value) headers.append(name, item);
    else if (value !== undefined) headers.set(name, value);
  }
  const hasBody = method !== "GET" && method !== "HEAD";
  return new Request(url, {
    method,
    headers,
    body: hasBody ? (Readable.toWeb(req) as ReadableStream<Uint8Array>) : undefined,
    duplex: "half",
  } as RequestInit);
}

async function send(res: ServerResponse, response: Response, headOnly: boolean): Promise<void> {
  res.statusCode = response.status;
  response.headers.forEach((value, name) => res.setHeader(name, value));
  const body = headOnly || !response.body ? undefined : Buffer.from(await response.arrayBuffer());
  if (body) res.setHeader("content-length", body.byteLength);
  res.end(body);
}
