import { forwardToBackend } from '../../../../../lib/proxyBackend';

// POST /api/owner/settings/email/test: sign in to the mail server; nothing is sent.
export async function POST(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/email/test', 'POST');
}
