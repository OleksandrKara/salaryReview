'use client';

import { useEffect, useState } from 'react';
import { Spinner } from '../../../components/Spinner';

interface Reminder { enabled: boolean; daysBefore: number }

const INPUT = 'w-24 rounded border border-zinc-300 px-2 py-2 text-base sm:py-1.5 sm:text-sm';

/** A Telegram message to the team before a signed agreement's balance falls due and no balance invoice exists. */
export default function BalanceReminder() {
  const [form, setForm] = useState<{ enabled: boolean; daysBefore: string } | null>(null);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<{ ok: boolean; text: string } | null>(null);

  useEffect(() => {
    fetch('/api/owner/settings/stripe/balance-reminder', { cache: 'no-store' })
      .then(async (res) => {
        if (!res.ok) return;
        const r = await res.json() as Reminder;
        setForm({ enabled: r.enabled, daysBefore: String(r.daysBefore) });
      })
      .catch(() => {});
  }, []);

  async function save(e: React.FormEvent) {
    e.preventDefault();
    if (!form) return;
    setBusy(true);
    setMessage(null);
    try {
      const res = await fetch('/api/owner/settings/stripe/balance-reminder', {
        method: 'PUT', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled: form.enabled, daysBefore: Number(form.daysBefore) }),
      });
      const body = await res.json().catch(() => null);
      setMessage(res.ok ? { ok: true, text: 'Saved' } : { ok: false, text: (body as { message?: string } | null)?.message ?? 'Failed to save' });
    } catch {
      setMessage({ ok: false, text: 'Failed to save' });
    } finally {
      setBusy(false);
    }
  }

  if (!form) return null;
  const change = (patch: Partial<typeof form>) => { setForm({ ...form, ...patch }); setMessage(null); };
  const days = Number(form.daysBefore);

  return (
    <form onSubmit={save} className="mt-6 flex min-w-0 flex-col gap-3 rounded-lg p-4 ring-1 ring-zinc-200" data-testid="balance-reminder">
      <h2 className="text-sm font-semibold text-zinc-900">Balance due reminder</h2>
      <p className="text-sm text-zinc-600">
        A message to the team chat in Telegram before a signed agreement&apos;s balance falls due, when there is no balance invoice yet.
        Nothing is created or sent to the student: open the lead and the Balance invoice is prefilled from the agreement.
      </p>
      <label className="flex items-center gap-2 text-sm">
        <input type="checkbox" className="h-5 w-5" checked={form.enabled} onChange={(e) => change({ enabled: e.target.checked })} />
        Remind about balances
      </label>
      <label className="flex flex-wrap items-center gap-2 text-sm text-zinc-700">
        First message
        <input type="number" inputMode="numeric" min={0} max={60} className={INPUT} value={form.daysBefore} disabled={!form.enabled} onChange={(e) => change({ daysBefore: e.target.value })} />
        days before the due date
      </label>
      <p className="text-xs text-zinc-500">
        {Number.isInteger(days) && days >= 0 ? `A second message goes out on the due date if there is still no invoice.` : 'Use whole days from 0 to 60.'}
      </p>
      {message && <p role={message.ok ? 'status' : 'alert'} className={`text-sm ${message.ok ? 'text-green-700' : 'text-red-700'}`}>{message.text}</p>}
      <button type="submit" disabled={busy || !Number.isInteger(days) || days < 0 || days > 60} className="inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40 sm:self-start sm:py-2">
        {busy && <Spinner className="h-4 w-4" />}Save reminder
      </button>
    </form>
  );
}
