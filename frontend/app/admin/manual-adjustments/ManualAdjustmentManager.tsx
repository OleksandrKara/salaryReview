'use client';

import { useState } from 'react';
import { useRouter } from 'next/navigation';
import type { ManualAdjustment, Provider } from '../../lib/types';

const usd = (n: number) => n.toLocaleString('en-US', { style: 'currency', currency: 'USD' });
const signed = (n: number) => `${n < 0 ? '−' : '+'}${usd(Math.abs(n))}`;
const round2 = (n: number) => Math.round((n + Number.EPSILON) * 100) / 100;

type Kind = 'credit' | 'deduction' | 'flat';

const KINDS: { key: Kind; title: string; hint: string }[] = [
  { key: 'credit', title: 'Credit', hint: 'A service Square missed. Paid like a card service.' },
  { key: 'deduction', title: 'Deduction', hint: 'Take back a refunded service. Lowers commission.' },
  { key: 'flat', title: 'Flat amount', hint: 'Add or take exactly this much from the pay.' },
];

const input = 'w-full min-w-0 rounded border border-zinc-300 bg-white px-2 py-2 text-base focus:border-zinc-500 focus:outline-none sm:py-1.5 sm:text-sm';

function Field({ label, hint, children, className = '' }: { label: string; hint?: string; children: React.ReactNode; className?: string }) {
  return (
    <label className={`flex min-w-0 flex-col gap-1 text-sm ${className}`}>
      <span className="text-zinc-600">
        {label}
        {hint && <span className="ml-1 text-xs text-zinc-400">({hint})</span>}
      </span>
      {children}
    </label>
  );
}

function badge(c: ManualAdjustment): { text: string; cls: string } {
  if (c.kind === 'FLAT') return { text: 'Flat', cls: 'bg-sky-50 text-sky-700 ring-sky-200' };
  return c.gross < 0 ? { text: 'Deduction', cls: 'bg-red-50 text-red-700 ring-red-200' } : { text: 'Credit', cls: 'bg-emerald-50 text-emerald-700 ring-emerald-200' };
}

function halfLabel(date: string): string {
  if (!date) return '';
  const d = new Date(`${date}T12:00:00`);
  const month = d.toLocaleDateString('en-US', { month: 'long' });
  return d.getDate() <= 15 ? `1–15 ${month}` : `16–end of ${month}`;
}

/** What the entry will do to the provider, in plain words, before it is saved. */
function Impact({ kind, flatSign, amount, discount, tip, providerName, date, baseRate, cutoff }: {
  kind: Kind; flatSign: 1 | -1; amount: number; discount: number; tip: number; providerName: string; date: string;
  baseRate: number | null; cutoff: number | null;
}) {
  if (!(amount > 0)) return <p className="text-sm text-zinc-500">Enter an amount to see what it does.</p>;
  const who = providerName || 'The provider';
  const period = date ? ` for ${halfLabel(date)}` : '';
  if (kind === 'flat') {
    const v = flatSign * amount;
    return (
      <div className="flex flex-col gap-1 text-sm">
        <p><span className="font-semibold">{who}&apos;s pay{period}: {signed(v)}</span>, exactly.</p>
        <p className="text-zinc-500">No commission is taken on it, it does not count as a service, and revenue does not change.</p>
      </div>
    );
  }
  const sign = kind === 'credit' ? 1 : -1;
  const rate = baseRate ?? null;
  const counts = cutoff != null ? amount >= cutoff : null;
  return (
    <div className="flex flex-col gap-1 text-sm">
      <p>
        <span className="font-semibold">
          Commission {rate != null ? `≈ ${signed(sign * round2(amount * rate))}` : kind === 'credit' ? 'added' : 'taken off'}
        </span>
        {rate != null && ` (${Math.round(rate * 100)}% of ${usd(amount)})`}
        {tip > 0 ? `, plus the tip after the card fee` : ''}.
      </p>
      <p className="text-zinc-500">
        Revenue {sign > 0 ? '+' : '−'}{usd(amount)}
        {counts == null ? '. Counts as one service when it is at least the salon\'s service cutoff' : counts
          ? `. Counts as ${sign > 0 ? '+1' : '−1'} service toward the 60 for the higher rate` : `. Under ${usd(cutoff ?? 0)}, so it does not change the service count`}.
        {discount > 0 ? ` The ${usd(discount)} discount is paid by the salon.` : ''}
      </p>
      {kind === 'deduction' && (
        <p className="text-xs text-amber-700">To take back an exact amount from the pay instead (for example a free service), use Flat amount.</p>
      )}
    </div>
  );
}

export default function ManualAdjustmentManager({
  initialAdjustments,
  providers,
  canEdit,
  baseRate = null,
  priceCutoff = null,
}: {
  initialAdjustments: ManualAdjustment[];
  providers: Provider[];
  /** Manager view is read-only — no add form, no delete action (server enforces this too; see
   * SecurityConfig's manual-adjustments matchers). */
  canEdit: boolean;
  /** The salon's base commission rate and service price cutoff, when the viewer may read them, for the estimate only. */
  baseRate?: number | null;
  priceCutoff?: number | null;
}) {
  const router = useRouter();
  const [adjustments, setAdjustments] = useState(initialAdjustments);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  const [kind, setKind] = useState<Kind>('credit');
  const [flatSign, setFlatSign] = useState<1 | -1>(-1);
  const [providerId, setProviderId] = useState<number | ''>('');
  const [serviceDate, setServiceDate] = useState('');
  const [amount, setAmount] = useState('');
  const [discount, setDiscount] = useState('');
  const [tip, setTip] = useState('');
  const [serviceName, setServiceName] = useState('');

  const providerName = providers.find((p) => p.id === providerId)?.displayName ?? '';
  const magnitude = Number(amount);
  const needsReason = kind !== 'credit';

  async function refresh() {
    setAdjustments(await fetch('/api/manual-adjustments', { cache: 'no-store' }).then((r) => r.json()));
    router.refresh();
  }

  async function create(e: React.FormEvent) {
    e.preventDefault();
    setError('');
    if (needsReason && !serviceName.trim()) {
      setError(`A reason is required for a ${kind === 'flat' ? 'flat adjustment' : 'deduction'}.`);
      return;
    }
    if (!(magnitude > 0)) { setError('Enter an amount above zero.'); return; }
    setBusy(true);
    try {
      const body = kind === 'flat'
        ? { providerId: Number(providerId), serviceDate, kind: 'FLAT', flatAmount: round2(flatSign * magnitude), gross: 0, discount: 0, tip: 0, serviceName: serviceName.trim() }
        : {
            providerId: Number(providerId),
            serviceDate,
            gross: kind === 'deduction' ? -magnitude : magnitude,
            discount: kind === 'deduction' ? 0 : Number(discount || 0),
            tip: Number(tip || 0),
            serviceName: serviceName || null,
          };
      const res = await fetch('/api/manual-adjustments', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
      if (!res.ok) {
        const j = (await res.json().catch(() => null)) as { message?: string } | null;
        throw new Error(j?.message ?? `Could not save the ${kind === 'flat' ? 'flat adjustment' : kind}.`);
      }
      setProviderId(''); setServiceDate(''); setAmount(''); setDiscount(''); setTip(''); setServiceName('');
      await refresh();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to save');
    } finally {
      setBusy(false);
    }
  }

  async function remove(c: ManualAdjustment) {
    const what = c.kind === 'FLAT' ? 'flat adjustment' : c.gross < 0 ? 'deduction' : 'credit';
    if (!window.confirm(`Delete this ${what} for ${c.providerName}?`)) return;
    setError('');
    const res = await fetch(`/api/manual-adjustments/${c.id}`, { method: 'DELETE' });
    if (!res.ok && res.status !== 204) { setError('Could not delete.'); return; }
    await refresh();
  }

  const amountText = (c: ManualAdjustment) => (c.kind === 'FLAT' ? signed(c.flatAmount) : usd(c.gross));
  const amountColor = (c: ManualAdjustment) => ((c.kind === 'FLAT' ? c.flatAmount : c.gross) < 0 ? 'text-red-600' : 'text-zinc-800');
  const effect = (c: ManualAdjustment): string => {
    if (c.kind === 'FLAT') return 'Pay, exactly';
    if (baseRate == null) return 'Commission and count';
    return `≈ ${signed(round2(c.gross * baseRate))} commission`;
  };

  return (
    <div className="flex flex-col gap-6">
      {canEdit && (
        <form onSubmit={create} data-testid="manual-adjustment-form" className="flex flex-col gap-4 rounded-lg p-4 ring-1 ring-zinc-200">
          <div role="radiogroup" aria-label="What are you recording" className="grid gap-2 sm:grid-cols-3">
            {KINDS.map((k) => (
              <button
                key={k.key}
                type="button"
                role="radio"
                aria-checked={kind === k.key}
                data-testid={`manual-adjustment-kind-${k.key}`}
                onClick={() => { setKind(k.key); setError(''); }}
                className={`min-h-14 rounded-lg px-3 py-2 text-left ring-1 transition ${kind === k.key ? 'bg-zinc-900 text-white ring-zinc-900' : 'bg-white text-zinc-800 ring-zinc-300 hover:bg-zinc-50'}`}
              >
                <span className="block text-sm font-semibold">{k.title}</span>
                <span className={`block text-xs ${kind === k.key ? 'text-zinc-300' : 'text-zinc-500'}`}>{k.hint}</span>
              </button>
            ))}
          </div>

          <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
            <Field label="Provider">
              <select value={providerId} onChange={(e) => setProviderId(Number(e.target.value) || '')} required className={input}>
                <option value="">Select…</option>
                {providers.map((p) => <option key={p.id} value={p.id}>{p.displayName}</option>)}
              </select>
            </Field>
            <Field label={kind === 'flat' ? 'Date (decides the pay period)' : 'Service date'}>
              <input type="date" value={serviceDate} onChange={(e) => setServiceDate(e.target.value)} required className={input} />
            </Field>
            {kind === 'flat' && (
              <div className="flex min-w-0 flex-col gap-1 text-sm">
                <span className="text-zinc-600">Direction</span>
                <div role="radiogroup" aria-label="Add to pay or take from pay" className="grid grid-cols-2 gap-1 rounded-lg bg-zinc-100 p-1">
                  {([[-1, 'Take from pay'], [1, 'Add to pay']] as const).map(([v, label]) => (
                    <button key={v} type="button" role="radio" aria-checked={flatSign === v} onClick={() => setFlatSign(v)}
                      className={`min-h-9 rounded-md px-2 text-sm font-medium ${flatSign === v ? (v < 0 ? 'bg-white text-red-700 shadow-sm' : 'bg-white text-emerald-700 shadow-sm') : 'text-zinc-500'}`}>
                      {label}
                    </button>
                  ))}
                </div>
              </div>
            )}
            <Field label={kind === 'flat' ? 'Amount' : 'Amount'} hint={kind === 'flat' ? undefined : 'menu price'}>
              <input type="number" inputMode="decimal" step="0.01" min="0.01" value={amount} onChange={(e) => setAmount(e.target.value)} required className={input} />
            </Field>
            {kind === 'credit' && (
              <Field label="Discount" hint="optional">
                <input type="number" inputMode="decimal" step="0.01" min="0" value={discount} onChange={(e) => setDiscount(e.target.value)} className={input} />
              </Field>
            )}
            {kind !== 'flat' && (
              <Field label="Tip" hint={kind === 'deduction' ? 'only if she still keeps one' : 'optional'}>
                <input type="number" inputMode="decimal" step="0.01" min="0" value={tip} onChange={(e) => setTip(e.target.value)} className={input} />
              </Field>
            )}
            <Field label={kind === 'credit' ? 'Service' : 'Reason'} hint={kind === 'credit' ? 'optional' : 'shown on her salary message'} className={kind === 'flat' ? 'sm:col-span-2' : ''}>
              <input value={serviceName} onChange={(e) => setServiceName(e.target.value)} required={needsReason} maxLength={200} className={input}
                placeholder={kind === 'flat' ? 'e.g. Service done for a friend, not charged' : undefined} />
            </Field>
          </div>

          <div className="rounded-lg bg-zinc-50 p-3" aria-live="polite" data-testid="manual-adjustment-impact">
            <h3 className="mb-1 text-xs font-semibold uppercase tracking-wide text-zinc-500">What this does</h3>
            <Impact kind={kind} flatSign={flatSign} amount={magnitude} discount={Number(discount || 0)} tip={Number(tip || 0)}
              providerName={providerName} date={serviceDate} baseRate={baseRate} cutoff={priceCutoff} />
          </div>

          {error && <p role="alert" className="text-sm text-red-600">{error}</p>}
          <button
            type="submit"
            disabled={busy}
            data-testid="manual-adjustment-submit"
            className="min-h-11 rounded bg-zinc-900 px-4 py-2 text-sm font-medium text-white disabled:opacity-50 sm:self-start"
          >
            {busy ? 'Saving…' : kind === 'flat' ? (flatSign < 0 ? 'Take from pay' : 'Add to pay') : kind === 'deduction' ? 'Add deduction' : 'Add credit'}
          </button>
        </form>
      )}

      {/* Mobile: cards */}
      <div data-testid="manual-adjustment-list" className="flex flex-col gap-3 sm:hidden">
        {adjustments.length === 0 && <p className="py-4 text-center text-sm text-zinc-400">Nothing recorded yet.</p>}
        {adjustments.map((c) => {
          const b = badge(c);
          return (
            <div key={c.id} className="rounded-lg p-4 ring-1 ring-zinc-200">
              <div className="flex items-start justify-between gap-3">
                <div className="min-w-0">
                  <p className="font-medium text-zinc-800">{c.providerName} <span className={`ml-1 rounded px-1.5 py-0.5 text-[10px] font-medium ring-1 ${b.cls}`}>{b.text}</span></p>
                  <p className="text-sm text-zinc-500">{c.serviceDate}</p>
                  {c.serviceName && <p className="mt-0.5 break-words text-sm text-zinc-500">{c.serviceName}</p>}
                </div>
                <div className="shrink-0 text-right">
                  <p className={`font-semibold tabular-nums ${amountColor(c)}`}>{amountText(c)}</p>
                  <p className="text-xs text-zinc-400">{effect(c)}</p>
                  {c.kind !== 'FLAT' && (c.discount > 0 || c.tip > 0) && (
                    <p className="text-xs text-zinc-400">
                      {c.discount > 0 && `−${usd(c.discount)} disc`}{c.discount > 0 && c.tip > 0 && ' · '}{c.tip > 0 && `${usd(c.tip)} tip`}
                    </p>
                  )}
                </div>
              </div>
              {canEdit && (
                <div className="mt-3 border-t border-zinc-100 pt-3">
                  <button data-testid={`manual-adjustment-delete-${c.id}`} onClick={() => remove(c)} className="min-h-9 text-xs text-red-500 hover:text-red-700">Delete</button>
                </div>
              )}
            </div>
          );
        })}
      </div>

      {/* Desktop: table */}
      <div data-testid="manual-adjustment-table" className="hidden overflow-x-auto rounded-lg ring-1 ring-zinc-200 sm:block">
        <table className="w-full text-sm">
          <thead className="bg-zinc-50 text-left text-xs uppercase tracking-wide text-zinc-500">
            <tr>
              <th className="px-3 py-2">Provider</th>
              <th className="px-3 py-2">Type</th>
              <th className="px-3 py-2">Date</th>
              <th className="px-3 py-2 text-right">Amount</th>
              <th className="px-3 py-2">Effect on pay</th>
              <th className="px-3 py-2 text-right">Discount</th>
              <th className="px-3 py-2 text-right">Tip</th>
              <th className="px-3 py-2">Reason / Service</th>
              {canEdit && <th className="px-3 py-2"></th>}
            </tr>
          </thead>
          <tbody className="divide-y divide-zinc-100">
            {adjustments.map((c) => {
              const b = badge(c);
              return (
                <tr key={c.id} className="hover:bg-zinc-50">
                  <td className="px-3 py-2 font-medium">{c.providerName}</td>
                  <td className="px-3 py-2"><span className={`rounded px-1.5 py-0.5 text-[10px] font-medium ring-1 ${b.cls}`}>{b.text}</span></td>
                  <td className="px-3 py-2 tabular-nums text-zinc-600">{c.serviceDate}</td>
                  <td className={`px-3 py-2 text-right tabular-nums ${amountColor(c)}`}>{amountText(c)}</td>
                  <td className="px-3 py-2 text-xs text-zinc-500">{effect(c)}</td>
                  <td className="px-3 py-2 text-right tabular-nums text-zinc-500">{c.kind !== 'FLAT' && c.discount > 0 ? `−${usd(c.discount)}` : '—'}</td>
                  <td className="px-3 py-2 text-right tabular-nums text-zinc-500">{c.kind !== 'FLAT' && c.tip > 0 ? usd(c.tip) : '—'}</td>
                  <td className="max-w-xs break-words px-3 py-2 text-zinc-500">{c.serviceName ?? '—'}</td>
                  {canEdit && (
                    <td className="px-3 py-2 text-right">
                      <button data-testid={`manual-adjustment-delete-${c.id}`} onClick={() => remove(c)} className="text-xs text-red-500 hover:text-red-700">Delete</button>
                    </td>
                  )}
                </tr>
              );
            })}
            {adjustments.length === 0 && (
              <tr><td colSpan={canEdit ? 9 : 8} className="px-3 py-4 text-center text-zinc-400">Nothing recorded yet.</td></tr>
            )}
          </tbody>
        </table>
      </div>
    </div>
  );
}
