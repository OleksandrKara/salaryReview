import { forwardToBackend } from '../../../../../../lib/proxyBackend';

// POST makes a test agreement on a fictional student, DELETE removes it from SignNow and here.
export async function POST(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/signnow/agreement/trial', 'POST');
}

export async function DELETE(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/signnow/agreement/trial', 'DELETE');
}
