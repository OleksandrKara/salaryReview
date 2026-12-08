import { forwardToBackend } from '../../../../../lib/proxyBackend';

// GET/PUT /api/owner/settings/stripe/balance-reminder: Telegram reminder before a balance falls due.
export async function GET(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/stripe/balance-reminder', 'GET');
}

export async function PUT(req: Request): Promise<Response> {
  return forwardToBackend('/api/owner/settings/stripe/balance-reminder', 'PUT', await req.text());
}
