import { forwardToBackend } from '../../../../../lib/proxyBackend';

// POST /api/owner/settings/stripe/test: check the saved key and list what it may do.
export async function POST(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/stripe/test', 'POST');
}
