'use client';

import type { EmailComposer as Composer } from '../../lib/types';
import { AttachButton, StagedFiles } from '../../components/Attachments';

export interface EmailDraft {
  to: string;
  subject: string;
  body: string;
  /** A designed template, or '' for a plain email. */
  template: string;
  /** What the manager typed into the template's fields. */
  fields: Record<string, string>;
  /** null: use the subject the template suggests. */
  templateSubject: string | null;
}

export const EMPTY_EMAIL_DRAFT: EmailDraft = { to: '', subject: '', body: '', template: '', fields: {}, templateSubject: null };

// text-base on phones keeps iOS from zooming into the field on focus.
export const EMAIL_INPUT = 'w-full min-w-0 min-h-10 rounded-lg border border-zinc-300 px-3 py-2 text-base sm:min-h-0 sm:py-1.5 sm:text-sm';
const INPUT = EMAIL_INPUT;

export function TemplateSelect({ composer, value, onChange }: { composer: Composer; value: string; onChange: (template: string) => void }) {
  return (
    <label className="flex items-center gap-2 text-xs text-zinc-500">
      <span className="w-14 shrink-0">Template</span>
      <select aria-label="Template" data-testid="email-composer-template" className={`${INPUT} bg-white text-zinc-900`} value={value} onChange={(e) => onChange(e.target.value)}>
        <option value="">None, plain email</option>
        {composer.templates.map((t) => <option key={t.key} value={t.key}>{t.name}</option>)}
      </select>
    </label>
  );
}

export interface Attaching {
  files: File[];
  error: string | null;
  add: (files: File[]) => void;
  remove: (index: number) => void;
}

export default function EmailComposer({ composer, draft, sending, error, attaching, onChange, onSend }: {
  attaching: Attaching;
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
      className="flex max-h-[calc(var(--vvh,100dvh)*0.6)] scroll-pb-16 flex-col gap-2 overflow-y-auto p-3 sm:max-h-[min(18rem,calc(var(--vvh,100dvh)*0.5))] sm:gap-1.5 sm:py-2"
      onSubmit={(e) => { e.preventDefault(); if (ready && !sending) onSend(); }}
    >
      {composer.blockedReason && toChanged && (
        <p role="alert" className="rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700">{composer.blockedReason}</p>
      )}
      {error && <p role="alert" data-testid="email-composer-error" className="break-words rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-sm font-medium text-red-700">{error}</p>}
      {composer.templates.length > 0 && (
        <TemplateSelect composer={composer} value={draft.template}
          onChange={(template) => onChange({ ...draft, template, fields: {}, templateSubject: null })} />
      )}
      <label className="flex items-center gap-2 text-xs text-zinc-500">
        <span className="w-14 shrink-0">To</span>
        <input type="email" aria-label="To" data-testid="email-composer-to" className={INPUT} value={draft.to} onChange={(e) => onChange({ ...draft, to: e.target.value })} />
      </label>
      <label className="flex items-center gap-2 text-xs text-zinc-500">
        <span className="w-14 shrink-0">Subject</span>
        <input aria-label="Subject" data-testid="email-composer-subject" maxLength={200} className={INPUT} value={draft.subject} onChange={(e) => onChange({ ...draft, subject: e.target.value })} />
      </label>
      <textarea
        aria-label="Message"
        data-testid="email-composer-body"
        rows={3}
        placeholder="Write an email…"
        className={`${INPUT} min-h-24 shrink-0 resize-y sm:!min-h-16`}
        value={draft.body}
        onChange={(e) => onChange({ ...draft, body: e.target.value })}
        // After the keyboard has opened, bring the field out from under the Send bar.
        onFocus={(e) => { const field = e.currentTarget; setTimeout(() => field.scrollIntoView({ block: 'nearest' }), 350); }}
        onKeyDown={(e) => { if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) { e.preventDefault(); if (ready && !sending) onSend(); } }}
      />
      <div className="sticky -bottom-3 z-[1] -mx-3 -mb-3 flex shrink-0 flex-col gap-1.5 bg-[var(--paper)] px-3 py-2">
        {/* Inside the pinned bar, so what was just picked (or refused) is never hidden behind Send. */}
        {attaching.files.length > 0 && (
          <StagedFiles files={attaching.files} onRemove={attaching.remove} row />
        )}
        {attaching.error && <p role="alert" data-testid="email-attach-error" className="max-h-24 overflow-y-auto break-words rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-sm font-medium text-red-700">{attaching.error}</p>}
        <div className="flex items-center gap-2">
          <AttachButton onPick={attaching.add} />
          <p className="line-clamp-2 min-w-0 flex-1 text-xs text-zinc-500 [overflow-wrap:anywhere]" title={`From ${composer.from}${composer.signature ? ', signature is added below' : ''}`}>
            From {composer.from}{composer.signature ? ', signature is added below' : ''}
          </p>
          <button type="submit" data-testid="email-composer-send" disabled={!ready || sending}
            className="min-h-11 shrink-0 rounded-full bg-sky-600 px-4 py-2 text-sm font-medium text-white disabled:opacity-40">
            Send email
          </button>
        </div>
      </div>
    </form>
  );
}
