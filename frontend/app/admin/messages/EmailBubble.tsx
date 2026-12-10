'use client';

import { useState } from 'react';
import type { EmailMessageDto } from '../../lib/types';
import { AttachmentList } from '../../components/Attachments';
import { DirectionBadge } from '../../components/ChannelMarks';
import EmailText from '../../components/EmailText';
import { emailFileItems } from '../../lib/attachments';
import EmailLetterDialog from './EmailLetterDialog';

export const EMAIL_ATTACHMENTS = '/api/owner/automations/activity/attachments';

/** One email in the conversation: a card with a header like a mail app, so it never looks like a text bubble. */
export default function EmailBubble({ email, conversationKey, onOpenImage }: {
  email: EmailMessageDto;
  conversationKey: string;
  onOpenImage: (url: string) => void;
}) {
  const out = email.direction === 'OUTBOUND';
  const [open, setOpen] = useState(false);
  const letter = out ? Boolean(email.template) : email.hasHtml;
  return (
    <div
      data-testid="thread-email-bubble"
      data-direction={email.direction}
      className={`w-full min-w-0 max-w-[92%] overflow-hidden rounded-xl border-2 text-sm text-zinc-900 lg:max-w-[75%] ${out ? 'border-sky-300 bg-sky-50' : 'border-emerald-300 bg-emerald-50'}`}
    >
      <div className={`border-b px-3 py-2 ${out ? 'border-sky-200 bg-sky-100' : 'border-emerald-200 bg-emerald-100'}`}>
        <p className="flex flex-wrap items-center justify-between gap-x-2 gap-y-1">
          <DirectionBadge outbound={out} />
          <span className="text-[11px] tabular-nums text-zinc-700">
            {new Date(email.createdAt).toLocaleString('en-US', { hour: 'numeric', minute: '2-digit' })}
            {email.status === 'SENDING' ? ' · Sending…' : ''}
          </span>
        </p>
        <p data-testid="email-addresses" className="mt-1 text-[11px] text-zinc-700 [overflow-wrap:anywhere]">{email.from} → {email.to}</p>
        <p data-testid="email-subject" className="mt-0.5 font-semibold leading-snug [overflow-wrap:anywhere]">{email.subject || '(no subject)'}</p>
      </div>
      <div className="px-3 py-2">
        <EmailText body={email.body} quoted={email.quoted}
          className={`overflow-y-auto ${out && email.template ? 'max-h-24 text-zinc-600' : 'max-h-96'}`} />
        <AttachmentList items={emailFileItems(EMAIL_ATTACHMENTS, email.attachments)} onOpenImage={onOpenImage} className="mt-2" />
        {letter && (
          <button type="button" data-testid="thread-email-view-letter" onClick={() => setOpen(true)}
            className="mt-2 min-h-10 rounded-full bg-white px-4 text-sm font-medium !text-zinc-800 ring-1 ring-zinc-300 hover:bg-zinc-100 sm:min-h-8">
            {out ? 'View the letter' : 'View original'}
          </button>
        )}
        {open && <EmailLetterDialog conversationKey={conversationKey} id={email.id} subject={email.subject} onClose={() => setOpen(false)} />}
        {email.status === 'FAILED' && (
          <p className="mt-2 break-words rounded-md bg-red-50 px-2 py-1 text-xs font-medium text-red-800 ring-1 ring-red-200">
            Not delivered{email.error ? `: ${email.error}` : ''}
          </p>
        )}
      </div>
    </div>
  );
}
