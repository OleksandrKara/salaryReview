import { forwardToBackend } from '../../../../lib/proxyBackend';

// POST /api/leads/{id}/handled: the client was answered outside SMS; clears the needs-reply row.
export async function POST(_req: Request, ctx: { params: Promise<{ id: string }> }): Promise<Response> {
  const { id } = await ctx.params;
  return forwardToBackend(`/api/leads/${encodeURIComponent(id)}/handled`, 'POST', '{}');
}
