import { forwardToBackend } from '../../../../../lib/proxyBackend';

export async function GET(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/stripe/webhook', 'GET');
}

export async function PUT(req: Request): Promise<Response> {
  return forwardToBackend('/api/owner/settings/stripe/webhook', 'PUT', await req.text());
}
