import { handleBatch, publishBusinessEvents } from "@/features/data-ingestion/model/apiServer";
import { validateBusinessEvents } from "shared/ingestion/businessEvents";

export function POST(req: Request) {
  return handleBatch(req, { label: "Business events", validate: validateBusinessEvents, publish: publishBusinessEvents });
}
