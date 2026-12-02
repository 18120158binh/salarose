import { handleBatch } from "shared/ingestion/batchRoute";
import { publishBusinessEvents } from "shared/ingestion/businessEventProducer";
import { validateBusinessEvents } from "shared/ingestion/businessEvents";

export function POST(req: Request) {
  return handleBatch(req, { label: "Business events", validate: validateBusinessEvents, publish: publishBusinessEvents });
}
