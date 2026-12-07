import { forwardToBackend } from '../../../../../lib/proxyBackend';

// POST /api/owner/settings/stripe/import: read past Stripe payments into the lead timelines.
export async function POST(): Promise<Response> {
  return forwardToBackend('/api/owner/settings/stripe/import', 'POST');
}
