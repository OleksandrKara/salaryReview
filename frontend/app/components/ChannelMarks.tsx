// One visual language for who sent what: outgoing is blue, incoming is green, and the icon and the word say it too.

export function EnvelopeIcon({ size = 12, className = '' }: { size?: number; className?: string }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden className={`shrink-0 ${className}`}>
      <rect width="20" height="16" x="2" y="4" rx="2" /><path d="m22 7-8.970 5.7a1.94 1.94 0 0 1-2.06 0L2 7" />
    </svg>
  );
}

function BubbleIcon({ size = 12, className = '' }: { size?: number; className?: string }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden className={`shrink-0 ${className}`}>
      <path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z" />
    </svg>
  );
}

function Arrow({ outbound }: { outbound: boolean }) {
  return (
    <svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="3" strokeLinecap="round" strokeLinejoin="round" aria-hidden className="shrink-0">
      <path d={outbound ? 'M7 17 17 7M8 7h9v9' : 'M17 7 7 17M16 17H7V8'} />
    </svg>
  );
}

/** "Email · Sent" / "Email · Received" on top of an email. */
export function DirectionBadge({ outbound }: { outbound: boolean }) {
  return (
    <span data-testid="email-direction" className={`inline-flex shrink-0 items-center gap-1 rounded-full px-2 py-0.5 text-[11px] font-semibold text-white ${outbound ? 'bg-sky-700' : 'bg-emerald-800'}`}>
      <EnvelopeIcon size={12} />
      Email · {outbound ? 'Sent' : 'Received'}
      <Arrow outbound={outbound} />
    </span>
  );
}

/** The channel of a conversation's last message: envelope or text bubble, in the colour of its direction. */
export function ChannelIcon({ email, outbound }: { email: boolean; outbound: boolean }) {
  const words = `${email ? 'Email' : 'Text'} ${outbound ? 'sent' : 'received'}`;
  return (
    <span data-testid="channel-icon" data-channel={email ? 'EMAIL' : 'SMS'} title={words}
      className={`mr-1 inline-flex items-center align-[-1px] ${outbound ? 'text-sky-700' : 'text-emerald-700'}`}>
      {email ? <EnvelopeIcon size={13} /> : <BubbleIcon size={13} />}
      <span className="sr-only">{words}: </span>
    </span>
  );
}
