import { forwardMultipart, forwardToBackend } from '../../../../../../../lib/proxyBackend';

// GET/POST /api/owner/automations/activity/conversations/{key}/email: the emails of one conversation, and sending one
// (JSON, or multipart when files are attached).
async function path(ctx: { params: Promise<{ phoneNumber: string }> }): Promise<string> {
  const { phoneNumber } = await ctx.params;
  return `/api/owner/automations/activity/conversations/${encodeURIComponent(phoneNumber)}/email`;
}

export async function GET(_req: Request, ctx: { params: Promise<{ phoneNumber: string }> }): Promise<Response> {
  return forwardToBackend(await path(ctx), 'GET');
}

export async function POST(req: Request, ctx: { params: Promise<{ phoneNumber: string }> }): Promise<Response> {
  if ((req.headers.get('content-type') ?? '').startsWith('multipart/form-data')) return forwardMultipart(await path(ctx), req);
  return forwardToBackend(await path(ctx), 'POST', await req.text());
}
