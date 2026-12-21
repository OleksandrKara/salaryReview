import { forwardToBackend } from '../../../lib/proxyBackend';

// PUT /api/owner/provider-level: the owner sets or clears the level of an hourly master.
export async function PUT(req: Request): Promise<Response> {
  return forwardToBackend('/api/owner/provider-level', 'PUT', await req.text());
}
