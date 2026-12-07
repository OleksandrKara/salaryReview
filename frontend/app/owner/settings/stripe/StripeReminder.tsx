'use client';

import { useEffect, useState } from 'react';
import { Spinner } from '../../../components/Spinner';

interface Reminder { enabled: boolean; hours: number; repeatHours: number }

const INPUT = 'w-full rounded border border-zinc-300 px-2 py-2 text-base sm:py-1.5 sm:text-sm';

export default function StripeReminder() {
  const [form, setForm] = useState<{ enabled: boolean; hours: string; repeatHours: string } | null>(null);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<{ ok: boolean; text: string } | null>(null);

  useEffect(() => {
    fetch('/api/owner/settings/stripe/reminder', { cache: 'no-store' })
      .then(async (res) => {
        if (!res.ok) return;
        const r = await res.json() as Reminder;
        setForm({ enabled: r.enabled, hours: String(r.hours), repeatHours: String(r.repeatHours) });
      })
      .catch(() => {});
  }, []);

  async function save(e: React.FormEvent) {
    e.preventDefault();
    if (!form) return;
    setBusy(true);
    setMessage(null);
    try {
      const res = await fetch('/api/owner/settings/stripe/reminder', {
        method: 'PUT', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled: form.enabled, hours: Number(form.hours), repeatHours: Number(form.repeatHours) }),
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

  return (
    <form onSubmit={save} className="mt-6 flex min-w-0 flex-col gap-3 rounded-lg p-4 ring-1 ring-zinc-200" data-testid="stripe-reminder">
      <h2 className="text-sm font-semibold text-zinc-900">Unpaid invoice reminder</h2>
      <p className="text-sm text-zinc-600">A message to the team chat in Telegram. The student gets nothing from this.</p>
      <label className="flex items-center gap-2 text-sm">
        <input type="checkbox" className="h-5 w-5" checked={form.enabled} onChange={(e) => change({ enabled: e.target.checked })} />
        Remind when an invoice is not paid
      </label>
      <div className="grid grid-cols-2 items-end gap-3">
        <label className="text-sm text-zinc-700">Hours after sending
          <input type="number" inputMode="numeric" min={1} max={720} className={`${INPUT} mt-1`} value={form.hours} onChange={(e) => change({ hours: e.target.value })} />
        </label>
        <label className="text-sm text-zinc-700">Repeat every, hours (0 = once)
          <input type="number" inputMode="numeric" min={0} max={720} className={`${INPUT} mt-1`} value={form.repeatHours} onChange={(e) => change({ repeatHours: e.target.value })} />
        </label>
      </div>
      {message && <p role={message.ok ? 'status' : 'alert'} className={`text-sm ${message.ok ? 'text-green-700' : 'text-red-700'}`}>{message.text}</p>}
      <button type="submit" disabled={busy} className="inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40 sm:self-start sm:py-2">
        {busy && <Spinner className="h-4 w-4" />}Save reminder
      </button>
    </form>
  );
}
