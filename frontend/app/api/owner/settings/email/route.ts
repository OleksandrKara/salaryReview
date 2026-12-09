import { forwardToBackend } from '../../../../lib/proxyBackend';

// GET/PUT /api/owner/settings/email: the mailbox of this business (secrets never come back).
export async function GET(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/email', 'GET');
}

export async function PUT(req: Request): Promise<Response> {
  const body = await req.text();
  return forwardToBackend('/api/owner/settings/email', 'PUT', body || '{}');
}
