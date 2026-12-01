import { forwardToBackend } from '../../../../../../lib/proxyBackend';

export async function POST(_req: Request, ctx: { params: Promise<{ id: string; agreementId: string }> }): Promise<Response> {
  const { id, agreementId } = await ctx.params;
  return forwardToBackend(`/api/leads/${encodeURIComponent(id)}/agreements/${encodeURIComponent(agreementId)}/refresh`, 'POST');
}
