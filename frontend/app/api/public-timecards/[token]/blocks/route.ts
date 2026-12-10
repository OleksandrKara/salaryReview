const BACKEND = process.env.BACKEND_URL ?? 'http://localhost:8080';

export async function POST(req: Request, ctx: { params: Promise<{ token: string }> }): Promise<Response> {
  const { token } = await ctx.params;
  const res = await fetch(`${BACKEND}/api/public/timecards/${encodeURIComponent(token)}/blocks`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: (await req.text()) || '{}',
    cache: 'no-store',
  });
  return new Response(await res.text(), { status: res.status, headers: { 'Content-Type': 'application/json' } });
}
