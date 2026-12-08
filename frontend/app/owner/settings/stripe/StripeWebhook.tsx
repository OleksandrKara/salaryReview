'use client';

import { useEffect, useState } from 'react';
import { Spinner } from '../../../components/Spinner';

interface Webhook { testSecretMasked: string | null; liveSecretMasked: string | null; lastEventAt: string | null }

const URL_PATH = 'https://salon.akluxnails.com/api/public/webhooks/stripe';
const EVENTS = ['invoice.paid', 'invoice.payment_failed', 'invoice.voided', 'invoice.finalized', 'invoice.sent', 'payment_intent.succeeded', 'charge.refunded'];
const INPUT = 'w-full rounded border border-zinc-300 px-2 py-2 font-mono text-base sm:py-1.5 sm:text-sm';

export default function StripeWebhook() {
  const [saved, setSaved] = useState<Webhook | null>(null);
  const [test, setTest] = useState('');
  const [live, setLive] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<{ ok: boolean; text: string } | null>(null);

  useEffect(() => {
    fetch('/api/owner/settings/stripe/webhook', { cache: 'no-store' })
      .then(async (res) => { if (res.ok) setSaved(await res.json() as Webhook); })
      .catch(() => {});
  }, []);

  async function save(e: React.FormEvent) {
    e.preventDefault();
    setBusy(true);
    setMessage(null);
    try {
      const res = await fetch('/api/owner/settings/stripe/webhook', {
        method: 'PUT', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ testSecret: test || null, liveSecret: live || null }),
      });
      const body = await res.json().catch(() => null);
      if (!res.ok) { setMessage({ ok: false, text: (body as { message?: string } | null)?.message ?? 'Failed to save' }); return; }
      setSaved(body as Webhook);
      setTest('');
      setLive('');
      setMessage({ ok: true, text: 'Saved' });
    } catch {
      setMessage({ ok: false, text: 'Failed to save' });
    } finally {
      setBusy(false);
    }
  }

  const field = (id: string, label: string, value: string, set: (v: string) => void, masked: string | null | undefined) => (
    <label className="block text-sm text-zinc-700" htmlFor={id}>
      {label}
      <input id={id} className={`${INPUT} mt-1`} value={value} autoComplete="off" spellCheck={false}
        placeholder={masked ? `Saved ${masked}. Leave blank to keep it` : 'Not saved yet'} onChange={(e) => set(e.target.value)} />
    </label>
  );

  return (
    <form onSubmit={save} className="mt-6 flex min-w-0 flex-col gap-3 rounded-lg p-4 ring-1 ring-zinc-200" data-testid="stripe-webhook">
      <h2 className="text-sm font-semibold text-zinc-900">Webhook</h2>
      <p className="text-sm text-zinc-600">
        Stripe tells the app at once when an invoice is paid. Without it the app checks every 15 minutes. In Stripe add an
        endpoint with this address, then paste its signing secret here. Test and live endpoints have different secrets.
      </p>
      <input readOnly aria-label="Webhook address" value={URL_PATH} onFocus={(e) => e.target.select()} className={`${INPUT} bg-zinc-50`} />
      <p className="break-words text-xs text-zinc-500">Events: {EVENTS.join(', ')}</p>
      {field('stripe-test-webhook', 'Test signing secret (starts with whsec_)', test, setTest, saved?.testSecretMasked)}
      {field('stripe-live-webhook', 'Live signing secret (starts with whsec_)', live, setLive, saved?.liveSecretMasked)}
      <p className="text-xs text-zinc-500">
        {saved?.lastEventAt ? `Last event received ${new Date(saved.lastEventAt).toLocaleString('en-US', { timeZone: 'America/Los_Angeles' })} PT` : 'No events received yet'}
      </p>
      {message && <p role={message.ok ? 'status' : 'alert'} className={`text-sm ${message.ok ? 'text-green-700' : 'text-red-700'}`}>{message.text}</p>}
      <button type="submit" disabled={busy || (!test && !live)} className="inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40 sm:self-start sm:py-2">
        {busy && <Spinner className="h-4 w-4" />}Save secrets
      </button>
    </form>
  );
}
