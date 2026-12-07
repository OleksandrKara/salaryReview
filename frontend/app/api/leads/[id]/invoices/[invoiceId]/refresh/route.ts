import { forwardToBackend } from '../../../../../../lib/proxyBackend';

export async function POST(_req: Request, ctx: { params: Promise<{ id: string; invoiceId: string }> }): Promise<Response> {
  const { id, invoiceId } = await ctx.params;
  return forwardToBackend(`/api/leads/${encodeURIComponent(id)}/invoices/${encodeURIComponent(invoiceId)}/refresh`, 'POST');
}
