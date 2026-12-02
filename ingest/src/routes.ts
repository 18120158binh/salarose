import { completeImport, createImport, getImport, postRecords } from "shared/import/importApi";
import { handleBatch } from "shared/ingestion/batchRoute";
import { publishBusinessEvents, publishPersonEvents } from "shared/ingestion/businessEventProducer";
import { validateBusinessEvents } from "shared/ingestion/businessEvents";
import { validatePersonEvents } from "shared/ingestion/personEvents";

export type Method = "GET" | "POST";
export type Params = Readonly<Record<string, string>>;
export type Handler = (req: Request, params: Params) => Promise<Response>;

/** A path such as `/v1/imports/:run_id`. A `:name` segment matches one non-empty segment. */
export interface Route {
  path: string;
  methods: Partial<Record<Method, Handler>>;
}

// Every /v1 route of the data ingestion API and the data import's batch API (decision 0057), with the
// handlers studio served them with.
export const ROUTES: readonly Route[] = [
  {
    path: "/v1/events",
    methods: {
      POST: (req) => handleBatch(req, { label: "Person events", validate: validatePersonEvents, publish: publishPersonEvents }),
    },
  },
  {
    path: "/v1/business-events",
    methods: {
      POST: (req) =>
        handleBatch(req, { label: "Business events", validate: validateBusinessEvents, publish: publishBusinessEvents }),
    },
  },
  { path: "/v1/imports", methods: { POST: (req) => createImport(req) } },
  { path: "/v1/imports/:run_id", methods: { GET: (req, params) => getImport(req, params.run_id) } },
  { path: "/v1/imports/:run_id/complete", methods: { POST: (req, params) => completeImport(req, params.run_id) } },
  { path: "/v1/records/:record_type", methods: { POST: (req, params) => postRecords(req, params.record_type) } },
];

export type Match = { route: Route; params: Params } | null;

/**
 * The route whose path matches, with its decoded params. A trailing slash matches the path without it.
 * A segment that is not valid percent-encoding matches nothing.
 */
export function matchRoute(routes: readonly Route[], pathname: string): Match {
  const segments = pathname.replace(/\/+$/, "").split("/");
  for (const route of routes) {
    const pattern = route.path.split("/");
    if (pattern.length !== segments.length) continue;
    const params: Record<string, string> = {};
    let matched = true;
    for (let i = 0; i < pattern.length && matched; i++) {
      if (pattern[i].startsWith(":")) {
        const value = decodeSegment(segments[i]);
        if (value === null || value === "") matched = false;
        else params[pattern[i].slice(1)] = value;
      } else if (pattern[i] !== segments[i]) {
        matched = false;
      }
    }
    if (matched) return { route, params };
  }
  return null;
}

function decodeSegment(segment: string): string | null {
  try {
    return decodeURIComponent(segment);
  } catch {
    return null;
  }
}
