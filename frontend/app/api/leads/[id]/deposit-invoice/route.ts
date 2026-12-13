import { forwardToBackend } from '../../../../lib/proxyBackend';

type Ctx = { params: Promise<{ id: string }> };

export async function GET(_req: Request, ctx: Ctx): Promise<Response> {
  const { id } = await ctx.params;
  return forwardToBackend(`/api/leads/${encodeURIComponent(id)}/deposit-invoice`, 'GET');
}

export async function POST(req: Request, ctx: Ctx): Promise<Response> {
  const { id } = await ctx.params;
  return forwardToBackend(`/api/leads/${encodeURIComponent(id)}/deposit-invoice`, 'POST', await req.text());
}
