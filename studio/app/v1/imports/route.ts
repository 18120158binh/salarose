import { createImport } from "shared/import/importApi";

export function POST(req: Request) {
  return createImport(req);
}
