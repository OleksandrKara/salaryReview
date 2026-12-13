'use client';

import Link from 'next/link';
import { useCallback, useEffect, useRef, useState } from 'react';
import { Spinner } from '../../components/Spinner';
import type { InvoicePanelDto, InvoicePreview, LeadInvoice } from '../../lib/types';

const input = 'w-full min-w-0 rounded border border-zinc-300 bg-white px-2 py-2 text-base focus:border-zinc-500 focus:outline-none sm:text-sm';
const primary = 'inline-flex min-h-11 items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40';
const secondary = 'inline-flex min-h-11 items-center justify-center gap-2 rounded px-4 py-2.5 text-sm ring-1 ring-zinc-300 hover:bg-zinc-50 disabled:opacity-40';

function money(cents: number) {
  return new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD' }).format(cents / 100);
}

function day(iso: string) {
  const date = iso.length === 10 ? new Date(`${iso}T12:00:00Z`) : new Date(iso);
  return date.toLocaleDateString('en-US', { timeZone: 'America/Los_Angeles', month: 'short', day: 'numeric' });
}

function ago(iso: string) {
  const hours = Math.max(0, Math.round((Date.now() - new Date(iso).getTime()) / 3_600_000));
  return hours < 48 ? `${hours} h ago` : `${Math.round(hours / 24)} days ago`;
}

/**
 * Sends a deposit invoice to the student of the conversation that is open in Messages: the lead is found from the
 * phone number, the email, course and deposit come from the lead and the signed agreement, the server prices it, and
 * one confirmation sends it. An invoice that was already sent and is unpaid shows first, with what to do about it.
 */
export default function QuickInvoiceDialog({ phone, onClose }: { phone: string; onClose: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [leadId, setLeadId] = useState<number | null>(null);
  const [panel, setPanel] = useState<InvoicePanelDto | null>(null);
  const [state, setState] = useState<'loading' | 'ready' | 'nolead' | 'notacademy' | 'failed'>('loading');
  const [email, setEmail] = useState('');
  const [agreementId, setAgreementId] = useState<number | null>(null);
  const [deposit, setDeposit] = useState('');
  const [preview, setPreview] = useState<InvoicePreview | null>(null);
  const [problem, setProblem] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [again, setAgain] = useState(false);
  const [requestId, setRequestId] = useState(() => crypto.randomUUID());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [sent, setSent] = useState<LeadInvoice | null>(null);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    dialog.current?.showModal();
  }, []);

  const base = leadId ? `/api/leads/${leadId}/invoices` : '';

  const loadPanel = useCallback(async (id: number) => {
    const res = await fetch(`/api/leads/${id}/invoices`, { cache: 'no-store' });
    if (res.status === 409) { setState('notacademy'); return; }
    if (!res.ok) { setState('failed'); return; }
    const p = (await res.json()) as InvoicePanelDto;
    setPanel(p);
    return p;
  }, []);

  useEffect(() => {
    let live = true;
    (async () => {
      try {
        const found = await fetch(`/api/leads/lookup?phone=${encodeURIComponent(phone)}`, { cache: 'no-store' });
        const body = found.ok ? ((await found.json()) as { id?: number }) : {};
        if (!live) return;
        if (!body.id) { setState('nolead'); return; }
        setLeadId(body.id);
        const p = await loadPanel(body.id);
        if (!live || !p) return;
        const a = p.agreements[0] ?? null;
        setAgreementId(a?.id ?? null);
        setEmail(a?.studentEmail ?? p.defaults.studentEmail ?? '');
        setDeposit(String(a?.deposit ?? p.defaults.deposit));
        setState('ready');
      } catch {
        if (live) setState('failed');
      }
    })();
    return () => { live = false; };
  }, [phone, loadPanel]);

  const agreement = panel?.agreements.find((a) => a.id === agreementId) ?? null;
  const depositPaid = !!agreement && !!panel?.invoices.some((i) => i.agreementId === agreement.id && i.kind === 'DEPOSIT' && i.status === 'PAID');
  const openInvoice = panel?.invoices.find((i) => i.status === 'OPEN' && i.kind === 'DEPOSIT') ?? null;

  const form = panel && {
    kind: 'DEPOSIT' as const, agreementId, studentName: agreement?.studentName ?? panel.defaults.studentName ?? '', studentEmail: email,
    courseSlug: agreement?.courseSlug ?? null, courseName: agreement?.courseName ?? '', startDate: agreement?.startDate ?? null,
    tuition: agreement ? agreement.tuition : null, deposit: deposit.trim() === '' ? null : Number(deposit), amount: null,
    discountType: 'AMOUNT', discountValue: null, discountReason: '', dueDate: null, paymentMethods: panel.paymentMethods,
  };
  const payload = form ? JSON.stringify(form) : null;

  useEffect(() => {
    if (!payload || state !== 'ready' || depositPaid) return;
    const abort = new AbortController();
    const timer = setTimeout(() => {
      fetch(`${base}/preview`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: payload, signal: abort.signal })
        .then(async (res) => {
          const data = await res.json().catch(() => null);
          if (res.ok) { setPreview(data as InvoicePreview); setProblem(''); }
          else { setPreview(null); setProblem((data as { message?: string } | null)?.message ?? 'Could not build the preview'); }
        })
        .catch(() => { if (!abort.signal.aborted) setProblem('Could not build the preview'); });
    }, 350);
    return () => { clearTimeout(timer); abort.abort(); };
  }, [payload, base, state, depositPaid]);

  async function post(url: string, data?: unknown) {
    setBusy(true);
    setError('');
    try {
      const res = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: data ? JSON.stringify(data) : undefined });
      const json = await res.json().catch(() => null);
      if (!res.ok) setError((json as { message?: string } | null)?.message ?? 'Something went wrong. Try again.');
      return res.ok ? json : null;
    } catch {
      setError('No connection. Open the lead card to check before trying again.');
      return null;
    } finally {
      setBusy(false);
    }
  }

  async function send() {
    if (!form || !preview || !confirmed) return;
    const done = (await post(base, { ...form, dueDate: preview.dueDate, requestId, expectedTotalCents: preview.totalCents, confirmDuplicate: again })) as LeadInvoice | null;
    if (done) setSent(done);
  }

  async function act(i: LeadInvoice, action: 'send' | 'refresh') {
    if (!leadId) return;
    await post(`${base}/${i.id}/${action}`);
    await loadPanel(leadId);
  }

  async function copy(i: LeadInvoice) {
    try {
      await navigator.clipboard.writeText(i.hostedUrl as string);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      setError('Could not copy. Open the invoice page and copy its address.');
    }
  }

  const change = (fn: () => void) => { fn(); setPreview(null); setConfirmed(false); setRequestId(crypto.randomUUID()); setError(''); };

  return (
    <dialog ref={dialog} onClose={onClose} onCancel={(e) => { if (busy) e.preventDefault(); }} aria-label="Send a deposit invoice"
      className="m-auto w-[min(28rem,calc(100vw-1.5rem))] rounded-xl p-0 shadow-xl backdrop:bg-black/40">
      <div className="flex max-h-[90dvh] flex-col gap-3 overflow-y-auto p-4 text-sm">
        <div className="flex items-center justify-between gap-2">
          <h2 className="text-base font-semibold text-zinc-900">Deposit invoice</h2>
          <button type="button" className="min-h-11 min-w-11 text-xl text-zinc-500" aria-label="Close" onClick={() => dialog.current?.close()}>×</button>
        </div>

        {state === 'loading' && <p className="flex items-center gap-2 text-zinc-500"><Spinner className="h-4 w-4" />Loading</p>}
        {state === 'nolead' && <p>There is no lead card for this number yet, so there is no student to invoice.</p>}
        {state === 'notacademy' && <p>Invoices are for Academy students. This contact is not one.</p>}
        {state === 'failed' && <p role="alert" className="text-red-700">Could not load. Close this and try again.</p>}

        {state === 'ready' && panel && !sent && (
          <>
            {panel.blocked && (
              <p role="alert" className="rounded-lg bg-amber-50 p-3 text-amber-900 ring-1 ring-amber-200">
                {panel.blocked === 'NO_KEY' ? 'Stripe is not connected yet.' : 'Live invoices to real students are still switched off. Ask the owner to turn them on.'}
              </p>
            )}

            {openInvoice && (
              <div className="flex flex-col gap-2 rounded-lg bg-blue-50 p-3 ring-1 ring-blue-200" data-testid="quick-invoice-open">
                <p className="font-medium text-blue-950">
                  {money(openInvoice.amountCents)} deposit invoice is waiting for payment
                </p>
                <p className="text-xs text-blue-900">
                  {openInvoice.sentAt ? `Sent ${ago(openInvoice.sentAt)} to ${openInvoice.studentEmail}` : 'Created but not sent yet'}
                  {openInvoice.overdue ? ', overdue' : `, due ${day(openInvoice.dueDate)}`}. Staff get a Telegram reminder if it stays unpaid.
                </p>
                <div className="flex flex-wrap gap-2">
                  {openInvoice.hostedUrl && <button type="button" className={secondary} onClick={() => void copy(openInvoice)}>{copied ? 'Copied' : 'Copy link'}</button>}
                  <button type="button" className={secondary} disabled={busy || openInvoice.livemode} onClick={() => void act(openInvoice, 'send')} title={openInvoice.livemode ? 'Live invoices are emailed by Stripe from the lead card' : undefined}>
                    {openInvoice.sentAt ? 'Email again' : 'Send'}
                  </button>
                  <button type="button" className={secondary} disabled={busy} onClick={() => void act(openInvoice, 'refresh')}>Check status</button>
                </div>
              </div>
            )}

            {depositPaid ? (
              <p className="rounded-lg bg-green-50 p-3 text-green-900 ring-1 ring-green-200">
                The deposit for this course is already paid. The balance invoice is sent from the{' '}
                <Link className="underline" href={`/admin/leads/${leadId}`}>lead card</Link>.
              </p>
            ) : (
              <>
                {panel.agreements.length > 1 && (
                  <label className="text-sm">
                    <span className="mb-1 block text-zinc-600">Course</span>
                    <select className={input} value={agreementId ?? ''} onChange={(e) => change(() => {
                      const a = panel.agreements.find((x) => x.id === Number(e.target.value)) ?? null;
                      setAgreementId(a?.id ?? null);
                      if (a) { setEmail(a.studentEmail); setDeposit(String(a.deposit)); }
                    })}>
                      {panel.agreements.map((a) => <option key={a.id} value={a.id}>{a.courseName}, {day(a.startDate)}{a.status === 'SIGNED' ? '' : ' (not signed yet)'}</option>)}
                    </select>
                  </label>
                )}
                {panel.agreements.length === 1 && agreement && (
                  <p className="text-zinc-700">{agreement.studentName} · {agreement.courseName}, starts {day(agreement.startDate)}{agreement.status === 'SIGNED' ? '' : ' (agreement not signed yet)'}</p>
                )}
                {panel.agreements.length === 0 && (
                  <p className="rounded-lg bg-amber-50 p-3 text-amber-900 ring-1 ring-amber-200">
                    There is no agreement yet, so the invoice has no course. Make the agreement on the <Link className="underline" href={`/admin/leads/${leadId}`}>lead card</Link> first, or send a custom invoice there.
                  </p>
                )}
                <div className="grid gap-3 sm:grid-cols-[minmax(0,1fr)_7rem]">
                  <label className="min-w-0">
                    <span className="mb-1 block text-zinc-600">Student email</span>
                    <input className={input} type="email" inputMode="email" autoComplete="off" value={email} onChange={(e) => change(() => setEmail(e.target.value))} />
                  </label>
                  <label className="min-w-0">
                    <span className="mb-1 block text-zinc-600">Deposit, $</span>
                    <input className={input} type="number" inputMode="decimal" min={0} step="any" value={deposit} onChange={(e) => change(() => setDeposit(e.target.value))} />
                  </label>
                </div>

                <div className="rounded-lg bg-zinc-50 p-3" data-testid="quick-invoice-preview">
                  {!preview && <p className={problem ? 'text-amber-800' : 'text-zinc-500'}>{problem || 'Updating'}</p>}
                  {preview && (
                    <>
                      <p className="text-2xl font-semibold tabular-nums">{money(preview.totalCents)}</p>
                      <p className="text-zinc-600">to {preview.studentName}, {preview.studentEmail}</p>
                      <p className="text-zinc-600">Due {day(preview.dueDate)} · {preview.courseName}</p>
                    </>
                  )}
                </div>

                {preview?.duplicate && (
                  <label className="flex items-start gap-2 text-amber-900">
                    <input type="checkbox" className="mt-0.5 h-5 w-5" checked={again} onChange={(e) => setAgain(e.target.checked)} />
                    <span>A deposit invoice like this already exists ({money(preview.duplicate.amountCents)}). Send one more.</span>
                  </label>
                )}
                <label className="flex items-start gap-2 py-1">
                  <input type="checkbox" className="mt-0.5 h-5 w-5" checked={confirmed} disabled={!preview} onChange={(e) => setConfirmed(e.target.checked)} />
                  <span>The name, email and amount are right. Stripe emails the invoice to the student.</span>
                </label>
                {error && <p role="alert" className="break-words text-red-700">{error}</p>}
                <button type="button" className={primary} disabled={busy || !preview || preview.blocked !== null || !confirmed || (preview.duplicate !== null && !again)} onClick={() => void send()}>
                  {busy && <Spinner className="h-4 w-4" />}{preview ? `Send ${money(preview.totalCents)} invoice` : 'Send invoice'}
                </button>
                <p className="text-xs text-zinc-500">More options (discount, balance, custom amount) are on the <Link className="underline" href={`/admin/leads/${leadId}`}>lead card</Link>.</p>
              </>
            )}
          </>
        )}

        {sent && (
          <div className="flex flex-col gap-3" data-testid="quick-invoice-sent">
            <p className="rounded-lg bg-green-50 p-3 font-medium text-green-900 ring-1 ring-green-200">
              {sent.sentAt ? `Invoice of ${money(sent.amountCents)} sent to ${sent.studentEmail}` : `Invoice of ${money(sent.amountCents)} created but not emailed yet`}
            </p>
            {sent.lastError && <p className="text-amber-800">{sent.lastError}</p>}
            <p className="text-zinc-600">If it is not paid in 2 days, the staff chat in Telegram gets a reminder (every 2 days after that).</p>
            <div className="flex flex-wrap gap-2">
              {sent.hostedUrl && <button type="button" className={secondary} onClick={() => void copy(sent)}>{copied ? 'Copied' : 'Copy link'}</button>}
              <button type="button" className={primary} onClick={() => dialog.current?.close()}>Done</button>
            </div>
          </div>
        )}
      </div>
    </dialog>
  );
}
