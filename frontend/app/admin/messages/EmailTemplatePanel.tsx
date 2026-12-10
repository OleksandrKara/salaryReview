'use client';

import { useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { api } from '../../lib/api';
import type { EmailComposer as Composer, EmailPreviewResult, EmailTemplateField } from '../../lib/types';
import type { Attaching, EmailDraft } from './EmailComposer';
import { AttachButton, StagedFiles } from '../../components/Attachments';
import { EMAIL_INPUT, TemplateSelect } from './EmailComposer';
import EmailPreview from './EmailPreview';

const PREVIEW_DELAY_MS = 350;

export interface TemplateLetter { subject: string; html: string }

/** Writing from a designed template: a window of its own, so the letter has room to be read. */
export default function EmailTemplatePanel({ conversationKey, composer, draft, sending, error, attaching, onChange, onSend }: {
  attaching: Attaching;
  conversationKey: string;
  composer: Composer;
  draft: EmailDraft;
  sending: boolean;
  error: string | null;
  onChange: (draft: EmailDraft) => void;
  onSend: (letter: TemplateLetter) => void;
}) {
  const request = JSON.stringify({ to: draft.to.trim(), template: draft.template, fields: draft.fields });
  const [answer, setAnswer] = useState<{ request: string; data: EmailPreviewResult | null; error: string | null } | null>(null);
  const heading = useRef<HTMLHeadingElement>(null);

  const panel = useRef<HTMLFormElement>(null);

  useEffect(() => {
    const before = document.activeElement as HTMLElement | null;
    const overflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    heading.current?.focus();
    return () => { document.body.style.overflow = overflow; before?.focus?.(); };
  }, []);

  function onKey(e: React.KeyboardEvent) {
    if (e.key === 'Escape') { e.stopPropagation(); close(); return; }
    if (e.key !== 'Tab' || !panel.current) return;
    const f = Array.from(panel.current.querySelectorAll<HTMLElement>('button:not([disabled]), input, select'));
    if (f.length === 0) return;
    const a = document.activeElement;
    if (e.shiftKey && (a === f[0] || a === heading.current)) { e.preventDefault(); f[f.length - 1].focus(); }
    else if (!e.shiftKey && a === f[f.length - 1]) { e.preventDefault(); f[0].focus(); }
  }

  useEffect(() => {
    let cancelled = false;
    const handle = setTimeout(() => {
      api.previewEmail(conversationKey, JSON.parse(request))
        .then((data) => { if (!cancelled) setAnswer({ request, data, error: null }); })
        .catch((e) => { if (!cancelled) setAnswer({ request, data: null, error: e instanceof Error ? e.message : 'Preview failed' }); });
    }, PREVIEW_DELAY_MS);
    return () => { cancelled = true; clearTimeout(handle); };
  }, [conversationKey, request]);

  // The previous answer stays on screen while the next one loads, unless it belongs to another template.
  const data = answer?.data && answer.data.template === draft.template ? answer.data : null;
  const fresh = answer?.request === request;
  const subject = draft.templateSubject ?? data?.subject ?? '';
  const missing = data?.missing ?? [];
  const blockedTo = composer.to != null && draft.to.trim().toLowerCase() === composer.to;
  const ready = fresh && data != null && missing.length === 0 && draft.to.trim() !== '' && subject.trim() !== ''
    && !(composer.blockedReason && blockedTo);

  function close() { onChange({ ...draft, template: '', fields: {}, templateSubject: null }); }

  function setField(key: string, value: string) { onChange({ ...draft, fields: { ...draft.fields, [key]: value } }); }

  function control(f: EmailTemplateField) {
    const value = draft.fields[f.key] ?? f.value;
    const invalid = f.missing;
    const className = `${EMAIL_INPUT} ${invalid ? '!border-amber-500 bg-amber-50' : ''}`;
    const common = { id: `tpl-${f.key}`, 'data-testid': `template-field-${f.key}`, 'aria-invalid': invalid || undefined, className };
    if (f.type === 'select') {
      return (
        <select {...common} value={f.options.includes(value) ? value : ''} onChange={(e) => setField(f.key, e.target.value)}>
          <option value="" disabled>Choose…</option>
          {f.options.map((o) => <option key={o} value={o}>{o}</option>)}
        </select>
      );
    }
    return <input {...common} type={f.type} value={value} maxLength={500} onChange={(e) => setField(f.key, e.target.value)} />;
  }

  return createPortal(
    <div className="fixed inset-x-0 top-0 z-[65] flex h-[var(--vvh,100dvh)] justify-center sm:bg-black/50 sm:p-4">
    <form
      ref={panel}
      data-testid="email-template-panel"
      role="dialog"
      aria-modal="true"
      aria-labelledby="email-template-title"
      className="flex min-h-0 w-full max-w-6xl flex-col overflow-hidden bg-[var(--paper)] sm:rounded-2xl sm:shadow-xl"
      onSubmit={(e) => { e.preventDefault(); if (ready && !sending) onSend({ subject: subject.trim(), html: data.html }); }}
      onKeyDown={onKey}
    >
      <div className="flex shrink-0 items-center gap-2 border-b border-zinc-200 px-3 py-2">
        <h2 id="email-template-title" ref={heading} tabIndex={-1} className="min-w-0 flex-1 truncate font-sans text-base font-semibold outline-none">
          Email from a template
        </h2>
        <button type="button" onClick={close} data-testid="email-template-close" aria-label="Close template"
          className="flex h-11 w-11 shrink-0 items-center justify-center rounded-full text-2xl leading-none text-zinc-500 hover:bg-zinc-100">×</button>
      </div>
      {/* Phones scroll the fields and the letter together; wider screens keep them side by side. */}
      <div className="min-h-0 flex-1 overflow-y-auto overscroll-contain md:grid md:grid-cols-[20rem_minmax(0,1fr)] md:grid-rows-[minmax(0,1fr)] md:overflow-hidden lg:grid-cols-[24rem_minmax(0,1fr)]">
        <div className="flex min-w-0 flex-col gap-3 p-3 md:overflow-y-auto">
          {composer.blockedReason && blockedTo && (
            <p role="alert" className="rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-700">{composer.blockedReason}</p>
          )}
          <TemplateSelect composer={composer} value={draft.template}
            onChange={(template) => onChange({ ...draft, template, fields: {}, templateSubject: null })} />
          <label className="block text-xs text-zinc-500">To
            <input type="email" aria-label="To" data-testid="email-composer-to" className={`${EMAIL_INPUT} mt-1 text-zinc-900`} value={draft.to} onChange={(e) => onChange({ ...draft, to: e.target.value })} />
          </label>
          <label className="block text-xs text-zinc-500">Subject
            <input aria-label="Subject" data-testid="email-composer-subject" maxLength={200} className={`${EMAIL_INPUT} mt-1 text-zinc-900`} value={subject} onChange={(e) => onChange({ ...draft, templateSubject: e.target.value })} />
          </label>
          {data && data.fields.length > 0 && (
            <fieldset className="min-w-0 rounded-lg bg-zinc-50 p-3">
              <legend className="sr-only">Details used in the letter</legend>
              <div className="grid grid-cols-1 gap-2 min-[420px]:grid-cols-2 md:grid-cols-1 lg:grid-cols-2">
                {data.fields.map((f) => (
                  <div key={f.key} className={`min-w-0 ${f.type === 'url' || f.key === 'COURSES' ? 'min-[420px]:col-span-2 md:col-span-1 lg:col-span-2' : ''}`}>
                    <label htmlFor={`tpl-${f.key}`} className={`mb-1 block text-xs ${f.missing ? 'font-semibold text-amber-800' : 'text-zinc-500'}`}>
                      {f.label}{f.missing ? ' (fill in)' : ''}
                    </label>
                    {control(f)}
                  </div>
                ))}
              </div>
            </fieldset>
          )}
          <div className="flex min-w-0 flex-col items-start gap-2">
            <AttachButton onPick={attaching.add} />
            <StagedFiles files={attaching.files} onRemove={attaching.remove} />
            {attaching.error && <p role="alert" data-testid="email-attach-error" className="break-words text-sm font-medium text-red-700">{attaching.error}</p>}
          </div>
          {data?.warning && <p data-testid="email-template-warning" className="break-words rounded-lg border border-amber-200 bg-amber-50 px-3 py-2 text-sm text-amber-900">{data.warning}</p>}
          {answer?.error && fresh && <p role="alert" className="break-words text-sm text-red-700">{answer.error}</p>}
        </div>
        <div className="min-w-0 px-3 pb-3 md:overflow-y-auto md:border-l md:border-zinc-200 md:pt-3">
          <div className="mx-auto w-full max-w-[640px]">
            {data ? <EmailPreview html={data.html} title={`Preview: ${data.name}`} />
              : !answer?.error && <p className="p-4 text-center text-sm text-zinc-500">Loading preview…</p>}
          </div>
        </div>
      </div>
      <div className="shrink-0 border-t border-zinc-200 px-3 pt-2 pb-[max(0.5rem,env(safe-area-inset-bottom))]">
        {error && <p role="alert" data-testid="email-composer-error" className="mb-2 break-words rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-sm font-medium text-red-700">{error}</p>}
        <div className="flex w-full items-center gap-2">
          <p aria-live="polite" className={`min-w-0 flex-1 break-words text-xs ${missing.length ? 'text-amber-800' : 'text-zinc-500'}`}>
            {missing.length ? `Fill in: ${missing.join(', ')}` : `From ${composer.from}`}
          </p>
          <button type="submit" data-testid="email-composer-send" disabled={!ready || sending}
            className="min-h-11 shrink-0 rounded-full bg-sky-600 px-5 text-sm font-medium text-white disabled:opacity-40">
            Send email
          </button>
        </div>
      </div>
    </form>
    </div>,
    document.body,
  );
}
