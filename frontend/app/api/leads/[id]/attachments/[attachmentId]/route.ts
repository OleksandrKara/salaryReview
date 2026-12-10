import { forwardFile } from '../../../../../lib/proxyBackend';

// GET /api/leads/{id}/attachments/{attachmentId}[?download=1]: a file of this lead's own emails.
export async function GET(req: Request, ctx: { params: Promise<{ id: string; attachmentId: string }> }): Promise<Response> {
  const { id, attachmentId } = await ctx.params;
  return forwardFile(`/api/leads/${encodeURIComponent(id)}/attachments/${encodeURIComponent(attachmentId)}`, req);
}
