import { forwardToBackend } from '../../../../lib/proxyBackend';

// GET/PUT /api/owner/settings/stripe: the masked Stripe keys of this business.
export async function GET(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/stripe', 'GET');
}

export async function PUT(req: Request): Promise<Response> {
  const body = await req.text();
  return forwardToBackend('/api/owner/settings/stripe', 'PUT', body || '{}');
}
