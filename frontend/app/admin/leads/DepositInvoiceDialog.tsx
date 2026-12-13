'use client';

import Link from 'next/link';
import { useCallback, useEffect, useRef, useState } from 'react';
import { Spinner } from '../../components/Spinner';
import type { DepositInvoice, DepositPanel } from '../../lib/types';

const input = 'w-full min-w-0 rounded border border-zinc-300 bg-white px-2 py-2 text-base focus:border-zinc-500 focus:outline-none sm:text-sm';
const primary = 'inline-flex min-h-11 items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40';
const secondary = 'inline-flex min-h-11 items-center justify-center gap-2 rounded px-4 py-2.5 text-sm ring-1 ring-zinc-300 hover:bg-zinc-50 disabled:opacity-40';
const chip = (on: boolean) => `min-h-11 rounded-full px-4 py-1 text-sm font-medium ring-1 ${on ? 'bg-zinc-900 text-white ring-zinc-900' : 'bg-white text-zinc-700 ring-zinc-300 hover:bg-zinc-50'}`;

export const money = (cents: number) => new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD', minimumFractionDigits: cents % 100 === 0 ? 0 : 2 }).format(cents / 100);

export function day(iso: string) {
  const date = iso.length === 10 ? new Date(`${iso}T12:00:00Z`) : new Date(iso);
  return date.toLocaleDateString('en-US', { timeZone: 'America/Los_Angeles', month: 'short', day: 'numeric' });
}

function visitText(iso: string) {
  return new Date(iso).toLocaleString('en-US', { timeZone: 'America/Los_Angeles', weekday: 'short', month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' });
}

const waiting = (i: DepositInvoice) => i.status === 'UNPAID' || i.status === 'PARTIALLY_PAID';

/** Sends the PMU deposit as a Square invoice and shows the ones already out, with when managers get reminded. */
export default function DepositInvoiceDialog({ leadId, phone, onClose, onChanged }: {
  leadId?: number; phone?: string; onClose: () => void; onChanged?: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [id, setId] = useState<number | null>(leadId ?? null);
  const [panel, setPanel] = useState<DepositPanel | null>(null);
  const [state, setState] = useState<'loading' | 'ready' | 'nolead' | 'academy' | 'failed'>('loading');
  const [cents, setCents] = useState(10000);
  const [custom, setCustom] = useState('');
  const [email, setEmail] = useState('');
  const [another, setAnother] = useState(false);
  const [confirmed, setConfirmed] = useState(false);
  const [requestId, setRequestId] = useState(() => crypto.randomUUID());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [sent, setSent] = useState<DepositInvoice | null>(null);
  const [copied, setCopied] = useState<number | null>(null);
  const [cancelling, setCancelling] = useState<number | null>(null);

  useEffect(() => { dialog.current?.showModal(); }, []);

  const load = useCallback(async (leadIdentity: number) => {
    const res = await fetch(`/api/leads/${leadIdentity}/deposit-invoice`, { cache: 'no-store' });
    if (res.status === 409) { setState('academy'); return null; }
    if (!res.ok) { setState('failed'); return null; }
    const p = (await res.json()) as DepositPanel;
    setPanel(p);
    return p;
  }, []);

  useEffect(() => {
    let live = true;
    (async () => {
      try {
        let leadIdentity = leadId ?? null;
        if (leadIdentity == null) {
          const found = await fetch(`/api/leads/lookup?phone=${encodeURIComponent(phone ?? '')}`, { cache: 'no-store' });
          const body = found.ok ? ((await found.json()) as { id?: number }) : {};
          if (!live) return;
          if (!body.id) { setState('nolead'); return; }
          leadIdentity = body.id;
          setId(leadIdentity);
        }
        const p = await load(leadIdentity);
        if (!live || !p) return;
        setCents(p.defaultCents);
        setEmail(p.email ?? '');
        setState('ready');
      } catch {
        if (live) setState('failed');
      }
    })();
    return () => { live = false; };
  }, [leadId, phone, load]);

  const open = panel?.invoices.filter(waiting) ?? [];
  const showForm = !!panel && !panel.blocked && panel.hasSquareCustomer && (open.length === 0 || another);
  const customCents = custom.trim() === '' ? null : Math.round(Number(custom) * 100);
  const amount = customCents ?? cents;
  const amountOk = Number.isFinite(amount) && amount >= 1000 && amount <= 100000;
  const emailKnown = !!panel?.email;
  const emailOk = emailKnown || /^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(email.trim());

  const touch = (fn: () => void) => { fn(); setConfirmed(false); setRequestId(crypto.randomUUID()); setError(''); };

  async function post(url: string, body?: unknown) {
    setBusy(true);
    setError('');
    try {
      const res = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body ?? {}) });
      const json = await res.json().catch(() => null);
      if (!res.ok) { setError((json as { message?: string } | null)?.message ?? 'Something went wrong. Try again.'); return null; }
      return json;
    } catch {
      setError('No connection. Check the list before trying again.');
      return null;
    } finally {
      setBusy(false);
    }
  }

  async function send() {
    if (!id || !confirmed || !amountOk || !emailOk) return;
    const done = (await post(`/api/leads/${id}/deposit-invoice`, { amountCents: amount, email: email.trim(), requestId, confirmDuplicate: another })) as DepositInvoice | null;
    if (done) { setSent(done); onChanged?.(); await load(id); }
  }

  async function cancel(i: DepositInvoice) {
    if (!id) return;
    const done = await post(`/api/leads/${id}/deposit-invoice/${i.id}/cancel`);
    setCancelling(null);
    if (done) { await load(id); onChanged?.(); }
  }

  async function copy(i: DepositInvoice) {
    try {
      await navigator.clipboard.writeText(i.publicUrl as string);
      setCopied(i.id);
      setTimeout(() => setCopied(null), 2000);
    } catch {
      setError('Could not copy. Open the invoice and copy its address.');
    }
  }

  const appt = panel?.appointment ?? null;

  return (
    <dialog ref={dialog} onClose={onClose} onCancel={(e) => { if (busy) e.preventDefault(); }} aria-label="Send a deposit invoice"
      className="m-auto w-[min(28rem,calc(100vw-1.5rem))] rounded-xl p-0 shadow-xl backdrop:bg-black/40">
      <div className="flex max-h-[90dvh] flex-col gap-3 overflow-y-auto p-4 text-sm" data-testid="deposit-dialog">
        <div className="flex items-start justify-between gap-2">
          <div>
            <h2 className="text-base font-semibold text-zinc-900">Deposit invoice</h2>
            {panel?.name && <p className="text-zinc-600">{panel.name}</p>}
          </div>
          <button type="button" className="min-h-11 min-w-11 text-xl text-zinc-500" aria-label="Close" onClick={() => dialog.current?.close()}>×</button>
        </div>

        {state === 'loading' && <p className="flex items-center gap-2 text-zinc-500"><Spinner className="h-4 w-4" />Loading</p>}
        {state === 'nolead' && <p>There is no lead card for this number yet.</p>}
        {state === 'academy' && <p>This is an Academy student. Academy invoices are sent from the lead card.</p>}
        {state === 'failed' && <p role="alert" className="text-red-700">Could not load. Close this and try again.</p>}

        {state === 'ready' && panel && (
          <>
            {panel.blocked === 'NO_SQUARE' && <p role="alert" className="rounded-lg bg-amber-50 p-3 text-amber-900 ring-1 ring-amber-200">Square is not connected for this business.</p>}
            {panel.blocked === 'NO_DEPOSIT_ITEM' && <p role="alert" className="rounded-lg bg-amber-50 p-3 text-amber-900 ring-1 ring-amber-200">There is no &quot;Deposit&quot; item in Square, so an invoice cannot be made.</p>}
            {!panel.blocked && !panel.hasSquareCustomer && (
              <p className="rounded-lg bg-amber-50 p-3 text-amber-900 ring-1 ring-amber-200">
                This lead has no Square profile yet. Match it on the <Link className="underline" href={`/admin/leads/${id}`}>lead card</Link> first.
              </p>
            )}

            {panel.invoices.length > 0 && (
              <ul className="flex flex-col gap-2" data-testid="deposit-list">
                {panel.invoices.slice(0, 4).map((i) => (
                  <li key={i.id} className={`flex flex-col gap-2 rounded-lg p-3 ring-1 ${waiting(i) ? 'bg-blue-50 ring-blue-200' : i.status === 'PAID' ? 'bg-green-50 ring-green-200' : 'bg-zinc-50 ring-zinc-200'}`}>
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="font-semibold tabular-nums">{money(i.amountCents)}{i.number ? ` · #${i.number}` : ''}</span>
                      <span className="text-xs font-semibold">
                        {waiting(i) ? (i.paidCents > 0 ? `Part paid ${money(i.paidCents)}` : 'Waiting for payment') : i.status === 'PAID' ? 'Paid' : i.status === 'CANCELED' ? 'Cancelled' : i.status.toLowerCase()}
                      </span>
                    </div>
                    <p className="text-xs text-zinc-600">
                      {i.createdAt ? `Sent ${day(i.createdAt)}` : 'Not sent'}{i.dueDate ? `, due ${day(i.dueDate)}` : ''}{i.origin === 'SQUARE' ? ', made in Square' : ''}
                    </p>
                    {waiting(i) && (
                      <div className="flex flex-wrap gap-2">
                        {i.publicUrl && <button type="button" className={secondary} onClick={() => void copy(i)}>{copied === i.id ? 'Copied' : 'Copy link'}</button>}
                        {cancelling !== i.id && <button type="button" className={`${secondary} text-red-700`} disabled={busy} onClick={() => setCancelling(i.id)}>Cancel invoice</button>}
                        {cancelling === i.id && (
                          <>
                            <button type="button" className={`${primary} bg-red-700`} disabled={busy} onClick={() => void cancel(i)}>Cancel it</button>
                            <button type="button" className={secondary} onClick={() => setCancelling(null)}>Keep</button>
                          </>
                        )}
                      </div>
                    )}
                  </li>
                ))}
              </ul>
            )}

            {!panel.blocked && panel.hasSquareCustomer && (
              <div className="rounded-lg bg-zinc-50 p-3 text-xs text-zinc-700" data-testid="deposit-reminders">
                {appt ? (
                  <>
                    <p className="font-medium text-zinc-900">Next visit: {visitText(appt.startAt)}</p>
                    <p>
                      If the deposit is not paid, managers get a Telegram reminder
                      {appt.threeDayReminder && appt.threeDayDate ? ` on ${day(appt.threeDayDate)} (3 days before) and` : ' only'} on {day(appt.oneDayDate)} (the day before), at 9:00 AM.
                      {!appt.threeDayReminder && ' The visit is less than 5 days away, so there is no 3 day reminder.'}
                    </p>
                  </>
                ) : (
                  <p>No upcoming visit found for this client, so managers will not get reminders. Book the visit and they start by themselves.</p>
                )}
              </div>
            )}

            {open.length > 0 && !another && !panel.blocked && panel.hasSquareCustomer && (
              <button type="button" className={secondary} onClick={() => setAnother(true)}>Send another deposit invoice</button>
            )}

            {showForm && !sent && (
              <>
                <fieldset>
                  <legend className="mb-1 text-zinc-600">Deposit</legend>
                  <div className="flex flex-wrap gap-2">
                    {panel.chips.map((c) => (
                      <button key={c} type="button" aria-pressed={custom === '' && cents === c} className={chip(custom === '' && cents === c)}
                        onClick={() => touch(() => { setCents(c); setCustom(''); })}>{money(c)}</button>
                    ))}
                    <label className="flex min-h-11 items-center gap-1 rounded-full px-3 ring-1 ring-zinc-300">
                      <span className="text-zinc-500">$</span>
                      <input aria-label="Other amount" className="w-16 border-0 bg-transparent p-0 text-base focus:outline-none sm:text-sm" type="number" inputMode="decimal" min={10} max={1000} step="any"
                        placeholder="Other" value={custom} onChange={(e) => touch(() => setCustom(e.target.value))} />
                    </label>
                  </div>
                  {!amountOk && <p className="mt-1 text-xs text-amber-800">The deposit must be between $10 and $1,000.</p>}
                </fieldset>
                {emailKnown ? (
                  <p className="text-zinc-700">The invoice goes to <span className="font-medium">{panel.email}</span>.</p>
                ) : (
                  <label>
                    <span className="mb-1 block text-zinc-600">Client email (Square has none yet)</span>
                    <input className={input} type="email" inputMode="email" autoComplete="off" value={email} onChange={(e) => touch(() => setEmail(e.target.value))} />
                  </label>
                )}
                <p className="text-xs text-zinc-500">Square emails it today. The client can pay by card or bank, and Square reminds them itself.</p>
                <label className="flex items-start gap-2 py-1">
                  <input type="checkbox" className="mt-0.5 h-5 w-5" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} />
                  <span>{money(amount)} to {panel.name ?? 'this client'}{emailOk ? ` (${emailKnown ? panel.email : email.trim()})` : ''} is right</span>
                </label>
                {error && <p role="alert" className="break-words text-red-700">{error}</p>}
                <button type="button" className={primary} disabled={busy || !confirmed || !amountOk || !emailOk} onClick={() => void send()}>
                  {busy && <Spinner className="h-4 w-4" />}Send {amountOk ? money(amount) : ''} invoice
                </button>
              </>
            )}

            {sent && (
              <div className="flex flex-col gap-2" data-testid="deposit-sent">
                <p className="rounded-lg bg-green-50 p-3 font-medium text-green-900 ring-1 ring-green-200">Invoice of {money(sent.amountCents)} sent{panel.email ? ` to ${panel.email}` : ''}.</p>
                <div className="flex flex-wrap gap-2">
                  {sent.publicUrl && <button type="button" className={secondary} onClick={() => void copy(sent)}>{copied === sent.id ? 'Copied' : 'Copy link'}</button>}
                  <button type="button" className={primary} onClick={() => dialog.current?.close()}>Done</button>
                </div>
              </div>
            )}
            {!showForm && error && <p role="alert" className="break-words text-red-700">{error}</p>}
          </>
        )}
      </div>
    </dialog>
  );
}
