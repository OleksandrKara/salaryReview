import { forwardToBackend } from '../../../../../../lib/proxyBackend';

type Ctx = { params: Promise<{ id: string; invoiceId: string }> };

export async function POST(_req: Request, ctx: Ctx): Promise<Response> {
  const { id, invoiceId } = await ctx.params;
  return forwardToBackend(`/api/leads/${encodeURIComponent(id)}/deposit-invoice/${encodeURIComponent(invoiceId)}/cancel`, 'POST', '{}');
}
