import { forwardToBackend } from '../../../../../../lib/proxyBackend';

// POST: create or update the SignNow agreement template.
export async function POST(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/signnow/agreement/template', 'POST');
}
