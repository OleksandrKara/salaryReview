import { forwardToBackend } from '../../../../../../../lib/proxyBackend';

// POST: read the test agreement from SignNow again.
export async function POST(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/signnow/agreement/trial/check', 'POST');
}
