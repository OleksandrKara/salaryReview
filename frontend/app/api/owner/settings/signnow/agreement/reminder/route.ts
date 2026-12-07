import { forwardToBackend } from '../../../../../../lib/proxyBackend';

// GET/PUT /api/owner/settings/signnow/agreement/reminder: the Telegram reminder for unsigned agreements.
export async function GET(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/signnow/agreement/reminder', 'GET');
}

export async function PUT(req: Request): Promise<Response> {
  const body = await req.text();
  return forwardToBackend('/api/owner/settings/signnow/agreement/reminder', 'PUT', body || '{}');
}
