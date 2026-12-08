import { forwardToBackend } from '../../../../../lib/proxyBackend';

// PUT /api/owner/settings/stripe/live-invoices: the owner's switch for invoices to real students.
export async function PUT(req: Request): Promise<Response> {
  const body = await req.text();
  return forwardToBackend('/api/owner/settings/stripe/live-invoices', 'PUT', body || '{}');
}
