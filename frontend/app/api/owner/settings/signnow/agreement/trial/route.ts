import { forwardToBackend } from '../../../../../../lib/proxyBackend';

// POST makes a test agreement on a fictional student, DELETE removes it from SignNow and here.
export async function POST(req: Request): Promise<Response> {
  const course = new URL(req.url).searchParams.get('course');
  return forwardToBackend(`/api/owner/settings/signnow/agreement/trial${course ? `?course=${encodeURIComponent(course)}` : ''}`, 'POST');
}

export async function DELETE(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/signnow/agreement/trial', 'DELETE');
}
