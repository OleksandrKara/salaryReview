import { forwardToBackend } from '../../../../lib/proxyBackend';

// GET /api/owner/settings/signnow: read the masked SignNow connection.
export async function GET(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/signnow', 'GET');
}

// PUT /api/owner/settings/signnow: save settings and, with email + password, connect.
export async function PUT(req: Request): Promise<Response> {
  const body = await req.text();
  return forwardToBackend('/api/owner/settings/signnow', 'PUT', body || '{}');
}
