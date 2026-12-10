import { forwardFile } from '../../../../../../lib/proxyBackend';

// GET /api/owner/automations/activity/attachments/{id}[?download=1]: one email file of the signed-in business.
export async function GET(req: Request, ctx: { params: Promise<{ id: string }> }): Promise<Response> {
  const { id } = await ctx.params;
  return forwardFile(`/api/owner/automations/activity/attachments/${encodeURIComponent(id)}`, req);
}
