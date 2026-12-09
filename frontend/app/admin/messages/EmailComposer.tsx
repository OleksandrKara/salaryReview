'use client';

import type { EmailComposer as Composer } from '../../lib/types';

export interface EmailDraft { to: string; subject: string; body: string }

// text-base on phones keeps iOS from zooming into the field on focus.
const INPUT = 'w-full min-w-0 rounded-lg border border-zinc-300 px-3 py-2 text-base sm:py-1.5 sm:text-sm';

export default function EmailComposer({ composer, draft, sending, error, onChange, onSend }: {
  composer: Composer;
  draft: EmailDraft;
  sending: boolean;
  error: string | null;
  onChange: (draft: EmailDraft) => void;
  onSend: () => void;
}) {
  const ready = draft.to.trim() && draft.subject.trim() && draft.body.trim() && !composer.blockedReason;
  const toChanged = composer.to != null && draft.to.trim().toLowerCase() === composer.to;
  return (
    <form
      data-testid="email-composer"
      className="flex max-h-[60dvh] flex-col gap-2 overflow-y-auto p-3"
      onSubmit={(e) => { e.preventDefault(); if (ready && !sending) onSend(); }}
    >
      {composer.blockedReason && toChanged && (
        <p role="alert" className="rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700">{composer.blockedReason}</p>
      )}
      {error && <p role="alert" data-testid="email-composer-error" className="break-words rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-sm font-medium text-red-700">{error}</p>}
      <label className="flex items-center gap-2 text-xs text-zinc-500">
        <span className="w-12 shrink-0">To</span>
        <input type="email" aria-label="To" data-testid="email-composer-to" className={INPUT} value={draft.to} onChange={(e) => onChange({ ...draft, to: e.target.value })} />
      </label>
      <label className="flex items-center gap-2 text-xs text-zinc-500">
        <span className="w-12 shrink-0">Subject</span>
        <input aria-label="Subject" data-testid="email-composer-subject" maxLength={200} className={INPUT} value={draft.subject} onChange={(e) => onChange({ ...draft, subject: e.target.value })} />
      </label>
      <textarea
        aria-label="Message"
        data-testid="email-composer-body"
        rows={4}
        placeholder="Write an email…"
        className={`${INPUT} min-h-24 resize-y sm:min-h-28`}
        value={draft.body}
        onChange={(e) => onChange({ ...draft, body: e.target.value })}
        onKeyDown={(e) => { if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) { e.preventDefault(); if (ready && !sending) onSend(); } }}
      />
      <div className="flex items-center gap-2">
        <p className="min-w-0 flex-1 break-words text-xs text-zinc-400">
          From {composer.from}{composer.signature ? ', signature is added below' : ''}
        </p>
        <button type="submit" data-testid="email-composer-send" disabled={!ready || sending}
          className="min-h-10 shrink-0 rounded-full bg-sky-600 px-4 py-2 text-sm font-medium text-white disabled:opacity-40">
          Send email
        </button>
      </div>
    </form>
  );
}
