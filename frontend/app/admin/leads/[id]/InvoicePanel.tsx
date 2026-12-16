'use client';

import Link from 'next/link';
import { useCallback, useEffect, useRef, useState } from 'react';
import { Spinner } from '../../../components/Spinner';
import type { Agreement, InvoiceKind, InvoicePanelDto, InvoicePreview, LeadInvoice } from '../../../lib/types';

// text-base on phones keeps iOS from zooming into the field on focus.
const input = 'w-full min-w-0 rounded border border-zinc-300 bg-white px-2 py-2 text-base focus:border-zinc-500 focus:outline-none sm:py-1.5 sm:text-sm';
const primary = 'inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40 sm:py-2';
const secondary = 'inline-flex items-center justify-center gap-2 rounded px-4 py-2.5 text-sm ring-1 ring-zinc-300 hover:bg-zinc-50 disabled:opacity-40 sm:py-2';
const chip = (on: boolean) => `min-h-9 rounded-full px-3 py-1 text-xs font-medium ring-1 ${on ? 'bg-zinc-900 text-white ring-zinc-900' : 'bg-white text-zinc-700 ring-zinc-300 hover:bg-zinc-50'}`;

const KINDS: { key: InvoiceKind; label: string }[] = [
  { key: 'DEPOSIT', label: 'Deposit' },
  { key: 'BALANCE', label: 'Balance' },
  { key: 'CUSTOM', label: 'Custom' },
];
const METHODS: Record<string, string> = {
  card: 'Card and Apple Pay', link: 'Link', us_bank_account: 'Bank account', affirm: 'Affirm', klarna: 'Klarna',
};
// Suggestions only: nothing is applied until tapped.
const PRESETS = [
  { value: '300', reason: 'Package of two courses', label: '$300, two courses' },
  { value: '500', reason: 'Package of three Basic courses', label: '$500, three Basic courses' },
];

interface Draft {
  kind: InvoiceKind; agreementId: number | null; studentName: string; studentEmail: string; courseSlug: string;
  customName: string; startDate: string; tuition: string; deposit: string; amount: string;
  discountType: 'AMOUNT' | 'PERCENT'; discountValue: string; discountReason: string; dueDate: string; methods: string[];
}

function money(cents: number) {
  const value = new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD' }).format(Math.abs(cents) / 100);
  return cents < 0 ? `-${value}` : value;
}

function day(iso: string) {
  const date = iso.length === 10 ? new Date(`${iso}T12:00:00Z`) : new Date(iso);
  return date.toLocaleDateString('en-US', { timeZone: 'America/Los_Angeles', month: 'short', day: 'numeric', year: 'numeric' });
}

function statusOf(i: LeadInvoice): [string, string] {
  if (i.status === 'PAID') return ['Paid', 'bg-green-100 text-green-800'];
  if (i.status === 'VOID') return ['Voided', 'bg-zinc-100 text-zinc-500'];
  if (i.status === 'UNCOLLECTIBLE') return ['Uncollectible', 'bg-red-100 text-red-800'];
  if (i.status === 'CREATING') return ['Creating', 'bg-zinc-100 text-zinc-600'];
  if (i.overdue) return ['Overdue', 'bg-red-100 text-red-800'];
  return i.sentAt ? ['Sent', 'bg-blue-100 text-blue-800'] : ['Not sent', 'bg-amber-100 text-amber-900'];
}

function ModeBadge({ mode, big }: { mode: 'TEST' | 'LIVE'; big?: boolean }) {
  return (
    <span data-testid="invoice-mode" className={`rounded font-bold uppercase tracking-wide ${big ? 'block px-3 py-2 text-center text-lg' : 'px-2 py-0.5 text-[11px]'} ${mode === 'TEST' ? 'bg-amber-200 text-amber-950' : 'bg-red-700 text-white'}`}>
      {mode === 'TEST' ? 'Test mode' : 'Live mode'}
    </span>
  );
}

export default function InvoicePanel({ leadId, defaultName, isOwner, onChanged }: {
  leadId: number; defaultName: string | null; isOwner: boolean; onChanged: () => void;
}) {
  const base = `/api/leads/${leadId}/invoices`;
  const [panel, setPanel] = useState<InvoicePanelDto | null>(null);
  const [loadFailed, setLoadFailed] = useState(false);
  const [draft, setDraft] = useState<Draft | null>(null);
  const [preview, setPreview] = useState<InvoicePreview | null>(null);
  const [problem, setProblem] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [confirm, setConfirm] = useState<{ requestId: string; checked: boolean; again: boolean } | null>(null);
  const [voiding, setVoiding] = useState<number | null>(null);
  const [copied, setCopied] = useState<number | null>(null);
  const dialog = useRef<HTMLDialogElement>(null);

  const load = useCallback(() => fetch(`/api/leads/${leadId}/invoices`, { cache: 'no-store' })
    .then(async (res) => {
      if (!res.ok) throw new Error('load');
      setPanel(await res.json() as InvoicePanelDto);
      setLoadFailed(false);
    })
    .catch(() => setLoadFailed(true)), [leadId]);

  useEffect(() => { void load(); }, [load]);

  const agreement = draft ? panel?.agreements.find((a) => a.id === draft.agreementId) ?? null : null;
  const course = draft ? panel?.courses.find((c) => c.slug === draft.courseSlug) ?? null : null;

  function body(d: Draft) {
    const courseName = d.kind === 'CUSTOM' && d.customName.trim() ? d.customName : agreement?.courseName ?? course?.name ?? '';
    const number = (v: string) => (v.trim() === '' ? null : Number(v));
    return {
      kind: d.kind, agreementId: d.agreementId, studentName: d.studentName, studentEmail: d.studentEmail,
      courseSlug: d.courseSlug || null, courseName, startDate: d.startDate || null, tuition: number(d.tuition),
      deposit: number(d.deposit), amount: number(d.amount), discountType: d.discountType,
      discountValue: number(d.discountValue), discountReason: d.discountReason, dueDate: d.dueDate || null,
      paymentMethods: d.methods,
    };
  }

  const payload = draft ? JSON.stringify(body(draft)) : null;

  // The preview is computed by the server, the same way the invoice will be.
  useEffect(() => {
    if (!payload) return;
    const abort = new AbortController();
    const timer = setTimeout(() => {
      fetch(`/api/leads/${leadId}/invoices/preview`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: payload, signal: abort.signal })
        .then(async (res) => {
          const data = await res.json().catch(() => null);
          if (res.ok) { setPreview(data as InvoicePreview); setProblem(''); }
          else { setPreview(null); setProblem((data as { message?: string } | null)?.message ?? 'Could not build the preview'); }
        })
        .catch(() => { if (!abort.signal.aborted) setProblem('Could not build the preview'); });
    }, 350);
    return () => { clearTimeout(timer); abort.abort(); };
  }, [payload, leadId]);

  useEffect(() => {
    if (confirm && !dialog.current?.open) dialog.current?.showModal();
    if (!confirm && dialog.current?.open) dialog.current.close();
  }, [confirm]);

  function fromAgreement(a: Agreement | null, d: Draft): Draft {
    if (!a) return { ...d, agreementId: null };
    return {
      ...d, agreementId: a.id, studentName: a.studentName, studentEmail: a.studentEmail, courseSlug: a.courseSlug ?? '',
      startDate: a.startDate, tuition: String(a.tuition), deposit: String(a.deposit), dueDate: '',
    };
  }

  function open() {
    if (!panel) return;
    const d = panel.defaults;
    const a = panel.agreements[0] ?? null;
    const depositPaid = a && panel.invoices.some((i) => i.agreementId === a.id && i.kind === 'DEPOSIT' && i.status === 'PAID');
    setPreview(null);
    setProblem('');
    setError('');
    setDraft(fromAgreement(a, {
      kind: depositPaid ? 'BALANCE' : 'DEPOSIT', agreementId: null, studentName: defaultName ?? d.studentName ?? '',
      studentEmail: d.studentEmail ?? '', courseSlug: '', customName: '', startDate: '', tuition: '', deposit: String(d.deposit),
      amount: '', discountType: 'AMOUNT', discountValue: '', discountReason: '', dueDate: '', methods: panel.paymentMethods,
    }));
  }

  function change(patch: Partial<Draft>) {
    setDraft((d) => (d ? { ...d, ...patch } : d));
    setPreview(null);
    setError('');
  }

  async function post(url: string, data?: unknown): Promise<{ ok: boolean; data: unknown }> {
    setBusy(true);
    setError('');
    try {
      const res = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: data ? JSON.stringify(data) : undefined });
      const json = await res.json().catch(() => null);
      if (!res.ok) setError((json as { message?: string } | null)?.message ?? 'Something went wrong. Try again.');
      return { ok: res.ok, data: json };
    } catch {
      setError('No connection. Check the list below before trying again.');
      return { ok: false, data: null };
    } finally {
      setBusy(false);
    }
  }

  async function send() {
    if (!draft || !preview || !confirm?.checked) return;
    const done = await post(base, {
      ...body(draft), dueDate: preview.dueDate, requestId: confirm.requestId, expectedTotalCents: preview.totalCents,
      confirmDuplicate: confirm.again,
    });
    await load();
    if (done.ok) {
      setConfirm(null);
      setDraft(null);
      onChanged();
    }
  }

  async function act(i: LeadInvoice, action: 'send' | 'void' | 'refresh') {
    await post(`${base}/${i.id}/${action}`);
    setVoiding(null);
    await load();
    onChanged();
  }

  async function copy(i: LeadInvoice) {
    try {
      await navigator.clipboard.writeText(i.hostedUrl as string);
      setCopied(i.id);
      setTimeout(() => setCopied(null), 2000);
    } catch {
      setError('Could not copy. Open the invoice page and copy its address.');
    }
  }

  const field = (label: string, key: keyof Draft, props: React.InputHTMLAttributes<HTMLInputElement>) => (
    <label className="min-w-0 text-sm">
      <span className="mb-1 block text-zinc-600">{label}</span>
      <input name={`invoice-${key}`} className={input} value={String(draft?.[key] ?? '')} onChange={(e) => change({ [key]: e.target.value })} {...props} />
    </label>
  );

  return (
    <section className="flex min-w-0 flex-col gap-3 rounded-lg p-4 ring-1 ring-zinc-200" data-testid="lead-invoice">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-sm font-semibold text-zinc-900">Invoice</h2>
        {panel && panel.blocked !== 'NO_KEY' && <ModeBadge mode={panel.mode} />}
      </div>

      {!panel && !loadFailed && <p className="flex items-center gap-2 text-sm text-zinc-500"><Spinner className="h-4 w-4" />Loading</p>}
      {loadFailed && (
        <div className="flex flex-wrap items-center gap-3 text-sm text-red-700">
          <span role="alert">Could not load invoices.</span>
          <button type="button" className={secondary} onClick={() => { setLoadFailed(false); void load(); }}>Retry</button>
        </div>
      )}
      {panel?.blocked && (
        <div role="alert" className="rounded-lg bg-amber-50 p-3 text-sm text-amber-900 ring-1 ring-amber-200">
          <p>{panel.blocked === 'NO_KEY'
            ? 'Stripe is not connected yet.'
            : 'Live mode is on, but invoices to real students are still switched off. Turn on Live invoices in Stripe settings to send them.'}</p>
          {isOwner
            ? <Link href="/owner/settings/stripe" className="mt-1 inline-block py-1 font-medium underline">Stripe settings</Link>
            : <p>Ask the owner to set it up.</p>}
        </div>
      )}

      {panel && panel.invoices.length > 0 && !draft && (
        <ul className="flex flex-col gap-2">
          {panel.invoices.map((i) => {
            const [label, tone] = statusOf(i);
            const current = i.livemode === (panel.mode === 'LIVE');
            return (
              <li key={i.id} className="flex min-w-0 flex-col gap-2 rounded-lg p-3 ring-1 ring-zinc-200" data-testid="invoice-row">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="text-sm font-semibold tabular-nums">{money(i.amountCents)} · {KINDS.find((k) => k.key === i.kind)?.label}{i.livemode ? '' : ' · test'}</span>
                  <span className={`rounded-full px-2.5 py-1 text-xs font-semibold ${tone}`}>{label}</span>
                </div>
                <p className="break-words text-xs text-zinc-600">
                  {i.courseName} · to {i.studentEmail} · {i.paidAt ? `paid ${day(i.paidAt)}` : `due ${day(i.dueDate)}`}
                  {i.discountCents > 0 ? ` · discount ${money(i.discountCents)}` : ''}
                </p>
                {i.lastError && <p className="break-words text-xs text-amber-700">{i.lastError}</p>}
                <div className="flex flex-wrap gap-2">
                  {i.hostedUrl && i.status !== 'VOID' && (
                    <>
                      <a className={secondary} href={i.hostedUrl} target="_blank" rel="noreferrer">Open</a>
                      <button type="button" className={secondary} onClick={() => void copy(i)}>{copied === i.id ? 'Copied' : 'Copy link'}</button>
                    </>
                  )}
                  {i.status === 'OPEN' && current && (
                    <>
                      <button type="button" className={secondary} disabled={busy} onClick={() => void act(i, 'refresh')}>Check status</button>
                      {!i.livemode && <button type="button" className={secondary} disabled={busy} onClick={() => void act(i, 'send')}>{i.sentAt ? 'Email again' : 'Send'}</button>}
                      {voiding !== i.id && <button type="button" className={`${secondary} text-red-700 sm:ml-auto`} disabled={busy} onClick={() => setVoiding(i.id)}>{i.livemode ? 'Cancel invoice' : 'Void'}</button>}
                    </>
                  )}
                </div>
                {voiding === i.id && (
                  <div className="flex flex-col gap-2 rounded-lg bg-red-50 p-3 text-sm text-red-900 sm:flex-row sm:items-center">
                    <span className="sm:mr-auto">
                      {i.livemode ? 'This is a real invoice. Cancel it? ' : 'Void this invoice? '}The student can no longer pay it, and the unpaid reminders in Telegram stop. This cannot be undone.
                    </span>
                    <button type="button" className={`${primary} bg-red-700`} disabled={busy} onClick={() => void act(i, 'void')}>{i.livemode ? 'Cancel invoice' : 'Void invoice'}</button>
                    <button type="button" className={`${secondary} bg-white`} onClick={() => setVoiding(null)}>Keep</button>
                  </div>
                )}
              </li>
            );
          })}
        </ul>
      )}

      {panel && !draft && (
        <button type="button" className={`${panel.invoices.length ? secondary : primary} sm:self-start`} disabled={panel.blocked === 'NO_KEY'} onClick={open}>
          New invoice
        </button>
      )}

      {panel && draft && (
        <div className="flex min-w-0 flex-col gap-3">
          <div className="grid grid-cols-3 gap-1 rounded-lg bg-zinc-100 p-1" role="group" aria-label="Invoice type">
            {KINDS.map((k) => (
              <button key={k.key} type="button" aria-pressed={draft.kind === k.key} onClick={() => change({ kind: k.key, dueDate: '' })}
                className={`rounded-md px-2 py-2 text-sm font-medium sm:py-1.5 ${draft.kind === k.key ? 'bg-white text-zinc-900 shadow-sm' : 'text-zinc-500'}`}>
                {k.label}
              </button>
            ))}
          </div>

          <div className="grid min-w-0 gap-3 sm:grid-cols-2">
            {panel.agreements.length > 0 && (
              <label className="min-w-0 text-sm sm:col-span-2">
                <span className="mb-1 block text-zinc-600">Take the values from</span>
                <select className={input} value={draft.agreementId ?? ''} onChange={(e) => change(fromAgreement(panel.agreements.find((a) => a.id === Number(e.target.value)) ?? null, draft))}>
                  {panel.agreements.map((a) => <option key={a.id} value={a.id}>{a.status === 'SIGNED' ? 'Signed' : 'Not signed yet'}: {a.courseName}, {day(a.startDate)}</option>)}
                  <option value="">No agreement</option>
                </select>
              </label>
            )}
            {field('Student name', 'studentName', { maxLength: 100, autoComplete: 'off' })}
            {field('Student email', 'studentEmail', { type: 'email', maxLength: 100, autoComplete: 'off' })}
            {!agreement && (
              <>
                <label className="min-w-0 text-sm">
                  <span className="mb-1 block text-zinc-600">Course</span>
                  <select className={input} value={draft.courseSlug} onChange={(e) => {
                    const price = panel.courses.find((c) => c.slug === e.target.value)?.price;
                    change({ courseSlug: e.target.value, tuition: price == null ? '' : String(price) });
                  }}>
                    <option value="">Choose a course</option>
                    {panel.courses.map((c) => <option key={c.slug} value={c.slug}>{c.name}</option>)}
                  </select>
                </label>
                {field('Start date', 'startDate', { type: 'date', min: panel.defaults.today })}
              </>
            )}
          </div>

          <div className="grid min-w-0 gap-3 sm:grid-cols-2">
            {draft.kind === 'DEPOSIT' && field('Deposit, $', 'deposit', { type: 'number', inputMode: 'decimal', min: 0, step: 'any' })}
            {draft.kind === 'BALANCE' && field('Tuition, $', 'tuition', { type: 'number', inputMode: 'decimal', min: 0, step: 'any' })}
            {draft.kind === 'BALANCE' && field('Deposit already taken, $', 'deposit', { type: 'number', inputMode: 'decimal', min: 0, step: 'any' })}
            {draft.kind === 'CUSTOM' && field('What it is for', 'customName', { maxLength: 150, placeholder: agreement?.courseName ?? course?.name ?? '' })}
            {draft.kind === 'CUSTOM' && field('Amount, $', 'amount', { type: 'number', inputMode: 'decimal', min: 0, step: 'any' })}
            <label className="min-w-0 text-sm">
              <span className="mb-1 block text-zinc-600">Due date</span>
              <input type="date" className={input} min={panel.defaults.today} value={draft.dueDate || preview?.dueDate || ''} onChange={(e) => change({ dueDate: e.target.value })} />
              <span className="mt-1 block text-xs text-zinc-500">
                {draft.kind === 'BALANCE' ? `${panel.defaults.balanceDaysBeforeStart} days before the course, or today if it is closer` : `${panel.defaults.depositDaysToPay} days to pay`}
              </span>
            </label>
          </div>

          <fieldset className="flex min-w-0 flex-col gap-2 rounded-lg p-3 ring-1 ring-zinc-200">
            <legend className="px-1 text-sm text-zinc-600">Discount (optional)</legend>
            <div className="flex flex-wrap gap-1.5">
              {PRESETS.map((p) => {
                const on = draft.discountType === 'AMOUNT' && draft.discountValue === p.value && draft.discountReason === p.reason;
                return (
                  <button key={p.value} type="button" aria-pressed={on} className={chip(on)}
                    onClick={() => change(on ? { discountValue: '', discountReason: '' } : { discountType: 'AMOUNT', discountValue: p.value, discountReason: p.reason })}>
                    {p.label}
                  </button>
                );
              })}
            </div>
            <div className="grid min-w-0 grid-cols-[5rem_minmax(0,1fr)] gap-2 sm:grid-cols-[5rem_8rem_minmax(0,1fr)]">
              <select aria-label="Discount type" className={input} value={draft.discountType} onChange={(e) => change({ discountType: e.target.value as Draft['discountType'] })}>
                <option value="AMOUNT">$</option>
                <option value="PERCENT">%</option>
              </select>
              <input aria-label="Discount value" name="invoice-discountValue" className={input} type="number" inputMode="decimal" min={0} step="any" placeholder="0" value={draft.discountValue} onChange={(e) => change({ discountValue: e.target.value })} />
              <input aria-label="Discount reason" name="invoice-discountReason" className={`${input} col-span-2 sm:col-span-1`} maxLength={100} placeholder="Reason (the student sees it)" value={draft.discountReason} onChange={(e) => change({ discountReason: e.target.value })} />
            </div>
          </fieldset>

          <fieldset className="min-w-0 text-sm">
            <legend className="mb-1 text-zinc-600">Ways to pay</legend>
            <div className="flex flex-wrap gap-1.5">
              {panel.paymentMethods.map((m) => {
                const on = draft.methods.includes(m);
                return <button key={m} type="button" aria-pressed={on} className={chip(on)} onClick={() => change({ methods: on ? draft.methods.filter((x) => x !== m) : [...draft.methods, m] })}>{METHODS[m] ?? m}</button>;
              })}
            </div>
            <p className="mt-1 text-xs text-zinc-500">Afterpay is not available on Stripe invoices.</p>
          </fieldset>

          <div className="min-w-0 rounded-lg bg-zinc-50 p-3" data-testid="invoice-preview">
            <h3 className="mb-2 text-xs font-semibold uppercase tracking-wide text-zinc-500">What the student sees</h3>
            {!preview && <p className={`text-sm ${problem ? 'text-amber-800' : 'text-zinc-500'}`}>{problem || 'Updating'}</p>}
            {preview && (
              <div className="flex min-w-0 flex-col gap-2 rounded-lg bg-white p-4 shadow-sm ring-1 ring-zinc-200">
                <p className="break-words text-xs text-zinc-500">Billed to {preview.studentName}, {preview.studentEmail}</p>
                <p className="text-2xl font-semibold tabular-nums">{money(preview.totalCents)}</p>
                <p className="text-sm text-zinc-600">Due {day(preview.dueDate)}</p>
                <ul className="border-t border-zinc-200 pt-2 text-sm">
                  {preview.lines.map((l) => (
                    <li key={l.description} className="flex items-start justify-between gap-3 py-1">
                      <span className="min-w-0 break-words">{l.description}</span>
                      <span className="shrink-0 tabular-nums">{money(l.amountCents)}</span>
                    </li>
                  ))}
                  <li className="flex justify-between gap-3 border-t border-zinc-200 py-1 font-semibold"><span>Amount due</span><span className="tabular-nums">{money(preview.totalCents)}</span></li>
                </ul>
                <p className="text-xs text-zinc-500">
                  Pay with: {preview.paymentMethods.map((m) => METHODS[m] ?? m).join(', ')}. Stripe shows Affirm and Klarna only when the amount fits their limits.
                </p>
              </div>
            )}
          </div>

          {preview?.duplicate && (
            <p className="text-sm font-medium text-amber-800">
              An invoice like this already exists: {money(preview.duplicate.amountCents)}, {statusOf(preview.duplicate)[0].toLowerCase()}.
            </p>
          )}
          <div className="flex flex-col gap-2 sm:flex-row">
            <button type="button" className={primary} disabled={!preview || preview.blocked !== null} onClick={() => { setError(''); setConfirm({ requestId: crypto.randomUUID(), checked: false, again: false }); }}>
              Review and send
            </button>
            <button type="button" className={secondary} onClick={() => { setDraft(null); setError(''); }}>Cancel</button>
          </div>
        </div>
      )}

      {error && !confirm && <p role="alert" className="break-words text-sm text-red-700">{error}</p>}

      <dialog ref={dialog} onCancel={(e) => { e.preventDefault(); if (!busy) setConfirm(null); }} aria-label="Confirm the invoice"
        className="m-auto w-[min(24rem,calc(100vw-2rem))] rounded-xl p-0 shadow-xl backdrop:bg-black/40">
        {confirm && preview && (
          <div className="flex flex-col gap-3 p-4 text-sm">
            <ModeBadge mode={preview.mode} big />
            <dl className="grid grid-cols-[4rem_minmax(0,1fr)] gap-x-3 gap-y-1">
              <dt className="text-zinc-500">To</dt><dd className="break-words font-medium">{preview.studentName}<br />{preview.studentEmail}</dd>
              <dt className="text-zinc-500">Amount</dt><dd className="text-lg font-semibold tabular-nums">{money(preview.totalCents)}</dd>
              <dt className="text-zinc-500">Due</dt><dd className="font-medium">{day(preview.dueDate)}</dd>
            </dl>
            <p className="text-zinc-600">Stripe emails the invoice to the student.{preview.mode === 'TEST' ? ' In test mode no money moves.' : ''}</p>
            <label className="flex items-start gap-2 py-1">
              <input type="checkbox" className="mt-0.5 h-5 w-5" checked={confirm.checked} onChange={(e) => setConfirm({ ...confirm, checked: e.target.checked })} />
              <span>The name, email and amount are right</span>
            </label>
            {preview.duplicate && (
              <label className="flex items-start gap-2 py-1 text-amber-900">
                <input type="checkbox" className="mt-0.5 h-5 w-5" checked={confirm.again} onChange={(e) => setConfirm({ ...confirm, again: e.target.checked })} />
                <span>Send one more invoice of this type</span>
              </label>
            )}
            {error && <p role="alert" className="break-words text-red-700">{error}</p>}
            <div className="flex flex-col gap-2 sm:flex-row-reverse">
              <button type="button" className={primary} disabled={busy || !confirm.checked || (preview.duplicate !== null && !confirm.again)} onClick={() => void send()}>
                {busy && <Spinner className="h-4 w-4" />}Send invoice
              </button>
              <button type="button" className={secondary} disabled={busy} onClick={() => setConfirm(null)}>Back</button>
            </div>
          </div>
        )}
      </dialog>
    </section>
  );
}
