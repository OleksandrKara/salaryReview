import { forwardToBackend } from '../../../../lib/proxyBackend';

export async function PUT(req: Request, { params }: { params: Promise<{ key: string }> }): Promise<Response> {
  const { key } = await params;
  return forwardToBackend(`/api/margins/divisions/${encodeURIComponent(key)}`, 'PUT', await req.text());
}
