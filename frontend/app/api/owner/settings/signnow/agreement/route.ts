import { forwardToBackend } from '../../../../../lib/proxyBackend';

// GET /api/owner/settings/signnow/agreement: template state, invite usage and the test agreement.
export async function GET(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/signnow/agreement', 'GET');
}
