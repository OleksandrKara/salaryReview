import { forwardToBackend } from '../../../../../../../lib/proxyBackend';

// GET/POST /api/owner/automations/activity/conversations/{key}/email: the emails of one conversation, and sending one.
async function path(ctx: { params: Promise<{ phoneNumber: string }> }): Promise<string> {
  const { phoneNumber } = await ctx.params;
  return `/api/owner/automations/activity/conversations/${encodeURIComponent(phoneNumber)}/email`;
}

export async function GET(_req: Request, ctx: { params: Promise<{ phoneNumber: string }> }): Promise<Response> {
  return forwardToBackend(await path(ctx), 'GET');
}

export async function POST(req: Request, ctx: { params: Promise<{ phoneNumber: string }> }): Promise<Response> {
  return forwardToBackend(await path(ctx), 'POST', await req.text());
}
