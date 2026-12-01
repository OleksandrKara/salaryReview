import { forwardToBackend } from '../../../../../../lib/proxyBackend';

// The signed PDF, streamed through the session proxy.
export async function GET(_req: Request, ctx: { params: Promise<{ id: string; agreementId: string }> }): Promise<Response> {
  const { id, agreementId } = await ctx.params;
  return forwardToBackend(`/api/leads/${encodeURIComponent(id)}/agreements/${encodeURIComponent(agreementId)}/pdf`, 'GET');
}
