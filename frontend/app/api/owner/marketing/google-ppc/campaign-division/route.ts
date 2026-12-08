import { forwardToBackend } from '../../../../../lib/proxyBackend';

export async function PUT(req: Request): Promise<Response> {
  return forwardToBackend('/api/owner/marketing/google-ppc/campaign-division', 'PUT', await req.text());
}
