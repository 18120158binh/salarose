import { handleBatch } from "shared/ingestion/batchRoute";
import { publishPersonEvents } from "shared/ingestion/businessEventProducer";
import { validatePersonEvents } from "shared/ingestion/personEvents";

// Person events, which event ingestion parses and stitches like tracker hits (DIA-FR-07).
export function POST(req: Request) {
  return handleBatch(req, { label: "Person events", validate: validatePersonEvents, publish: publishPersonEvents });
}
