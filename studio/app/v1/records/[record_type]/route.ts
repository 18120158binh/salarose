import { postRecords } from "shared/import/importApi";

export async function POST(req: Request, ctx: { params: Promise<{ record_type: string }> }) {
  return postRecords(req, (await ctx.params).record_type);
}
