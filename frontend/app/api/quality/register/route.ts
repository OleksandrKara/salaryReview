import { forwardToBackend } from '../../../lib/proxyBackend';

// Free fixes and redos register (owner/manager; the backend enforces the role).
export const GET = (req: Request) => forwardToBackend(`/api/quality/register${new URL(req.url).search}`, 'GET');
