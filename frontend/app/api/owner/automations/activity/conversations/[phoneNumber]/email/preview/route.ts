import { forwardToBackend } from '../../../../../../../../lib/proxyBackend';

// POST /api/owner/automations/activity/conversations/{key}/email/preview: a designed template filled for this client.
export async function POST(req: Request, ctx: { params: Promise<{ phoneNumber: string }> }): Promise<Response> {
  const { phoneNumber } = await ctx.params;
  return forwardToBackend(`/api/owner/automations/activity/conversations/${encodeURIComponent(phoneNumber)}/email/preview`, 'POST', await req.text());
}
