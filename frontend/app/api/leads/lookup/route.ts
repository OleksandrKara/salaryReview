import { forwardToBackend } from '../../../lib/proxyBackend';

export async function GET(req: Request): Promise<Response> {
  const phone = new URL(req.url).searchParams.get('phone') ?? '';
  return forwardToBackend(`/api/leads/lookup?phone=${encodeURIComponent(phone)}`, 'GET');
}
