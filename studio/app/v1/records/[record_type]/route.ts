import { postRecords } from "@/features/data-import/model/importApiServer";

export async function POST(req: Request, ctx: { params: Promise<{ record_type: string }> }) {
  return postRecords(req, (await ctx.params).record_type);
}
