import { createImport } from "@/features/data-import/model/importApiServer";

export function POST(req: Request) {
  return createImport(req);
}
