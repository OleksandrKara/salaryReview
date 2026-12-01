import { forwardToBackend } from '../../../../../lib/proxyBackend';

// POST /api/owner/settings/signnow/test: check the saved connection and list templates.
export async function POST(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/signnow/test', 'POST');
}
