import { forwardToBackend } from '../../../../../../../../../lib/proxyBackend';

// GET /api/owner/automations/activity/conversations/{key}/email/{id}/html: the design of one sent letter.
export async function GET(_req: Request, ctx: { params: Promise<{ phoneNumber: string; id: string }> }): Promise<Response> {
  const { phoneNumber, id } = await ctx.params;
  return forwardToBackend(`/api/owner/automations/activity/conversations/${encodeURIComponent(phoneNumber)}/email/${encodeURIComponent(id)}/html`, 'GET');
}
