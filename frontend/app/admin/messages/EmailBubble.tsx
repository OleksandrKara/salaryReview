import type { EmailMessageDto } from '../../lib/types';

export function EnvelopeIcon({ size = 12, className = '' }: { size?: number; className?: string }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden className={`shrink-0 ${className}`}>
      <rect width="20" height="16" x="2" y="4" rx="2" /><path d="m22 7-8.970 5.7a1.94 1.94 0 0 1-2.06 0L2 7" />
    </svg>
  );
}

/** One email in the conversation: a bordered card, so it never looks like a text bubble. */
export default function EmailBubble({ email }: { email: EmailMessageDto }) {
  const out = email.direction === 'OUTBOUND';
  return (
    <div
      data-testid="thread-email-bubble"
      data-direction={email.direction}
      className={`w-full max-w-[90%] rounded-xl border px-3 py-2 text-sm text-zinc-900 lg:max-w-[75%] ${out ? 'border-sky-300 bg-sky-50' : 'border-zinc-300 bg-white'}`}
    >
      <p className="flex min-w-0 items-start gap-1.5 text-[11px] text-zinc-500">
        <EnvelopeIcon className="mt-0.5" />
        <span className="min-w-0 break-all">Email · {email.from} → {email.to}</span>
      </p>
      <p className="mt-1 break-words font-semibold">{email.subject || '(no subject)'}</p>
      <p className="mt-1 max-h-96 overflow-y-auto whitespace-pre-wrap break-words">{email.body}</p>
      <p className="mt-1 text-[10px] tabular-nums text-zinc-400">
        {new Date(email.createdAt).toLocaleString('en-US', { hour: 'numeric', minute: '2-digit' })}
        {email.status === 'SENDING' ? ' · Sending…' : ''}
      </p>
      {email.status === 'FAILED' && (
        <p className="mt-1 break-words rounded-md bg-red-50 px-1.5 py-1 text-[11px] font-medium text-red-700">
          Not delivered{email.error ? `: ${email.error}` : ''}
        </p>
      )}
    </div>
  );
}
