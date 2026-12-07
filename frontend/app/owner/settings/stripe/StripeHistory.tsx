'use client';

import Link from 'next/link';
import { useCallback, useEffect, useState } from 'react';
import { Spinner } from '../../../components/Spinner';
import type { StripeImportReport, StripeUnmatchedPayment } from '../../../lib/types';

const REASONS: Record<StripeUnmatchedPayment['reason'], string> = {
  NO_MATCH: 'No lead with this email or phone',
  AMBIGUOUS: 'Matches more than one lead',
  NO_CONTACT: 'No email or phone in Stripe',
};

function money(cents: number, currency = 'usd') {
  return new Intl.NumberFormat('en-US', { style: 'currency', currency: currency.toUpperCase() }).format(cents / 100);
}

export default function StripeHistory() {
  const [report, setReport] = useState<StripeImportReport | null>(null);
  const [list, setList] = useState<StripeUnmatchedPayment[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const load = useCallback(() => fetch('/api/owner/settings/stripe/unmatched', { cache: 'no-store' })
    .then(async (res) => { if (res.ok) setList(await res.json() as StripeUnmatchedPayment[]); })
    .catch(() => {}), []);

  useEffect(() => { void load(); }, [load]);

  async function run() {
    setBusy(true);
    setError('');
    setReport(null);
    try {
      const res = await fetch('/api/owner/settings/stripe/import', { method: 'POST' });
      const body = await res.json().catch(() => null);
      if (!res.ok) setError((body as { message?: string } | null)?.message ?? 'The import failed. Run it again.');
      else setReport(body as StripeImportReport);
      await load();
    } catch {
      setError('The import failed. Run it again.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="mt-6 flex min-w-0 flex-col gap-3 rounded-lg p-4 ring-1 ring-zinc-200" data-testid="stripe-history">
      <h2 className="text-sm font-semibold text-zinc-900">Payment history</h2>
      <p className="text-sm text-zinc-600">
        Reads all past payments with the key in use (nothing is changed in Stripe) and adds them to the lead timelines.
        Safe to run again: each payment is added once.
      </p>
      <button type="button" onClick={() => void run()} disabled={busy} className="inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40 sm:self-start sm:py-2">
        {busy && <Spinner className="h-4 w-4" />}{busy ? 'Importing, this can take a minute' : 'Import history'}
      </button>
      {error && <p role="alert" className="break-words text-sm text-red-700">{error}</p>}
      {report && (
        <div role="status" className="flex flex-col gap-1 rounded-lg bg-zinc-50 p-3 text-sm" data-testid="stripe-import-report">
          <p className="font-medium">{report.mode === 'TEST' ? 'Test mode' : 'Live mode'}: {report.payments} payments, {money(report.paymentsCents)}</p>
          <p>Matched to leads: {report.matched}, {money(report.matchedCents)} ({report.newEntries} new)</p>
          <p>Not matched: {report.unmatched}, {money(report.unmatchedCents)} ({report.ambiguous} match several leads)</p>
          <p className="text-zinc-500">Not counted: {report.failed} failed, {report.refunded} fully refunded</p>
          {report.otherCurrency > 0 && <p className="text-zinc-500">{report.otherCurrency} payments in other currencies are not in the sums</p>}
          {report.warnings.map((w) => <p key={w} className="text-amber-700">{w}</p>)}
        </div>
      )}
      {list.length > 0 && (
        <details className="text-sm">
          <summary className="cursor-pointer py-1 font-medium text-zinc-700">Not matched, to check by hand ({list.length})</summary>
          <ul className="mt-2 flex flex-col gap-2">
            {list.map((p) => (
              <li key={p.stripeId} className="flex min-w-0 flex-col gap-0.5 rounded-lg p-2 ring-1 ring-zinc-200">
                <span className="font-medium">{money(p.amountCents, p.currency)} · {new Date(p.paidAt).toLocaleDateString('en-US', { timeZone: 'America/Los_Angeles', month: 'short', day: 'numeric', year: 'numeric' })}{p.livemode ? '' : ' · test'}</span>
                <span className="break-words text-zinc-700">{[p.payerName, p.email, p.phone].filter(Boolean).join(' · ') || 'No contact details'}</span>
                <span className="break-words text-zinc-500">{p.description}</span>
                <span className="text-amber-800">{REASONS[p.reason]}</span>
                {p.candidateLeadIds && (
                  <span className="flex flex-wrap gap-3">
                    {p.candidateLeadIds.split(',').map((id) => <Link key={id} href={`/admin/leads/${id}`} className="py-1 font-medium underline">Lead {id}</Link>)}
                  </span>
                )}
              </li>
            ))}
          </ul>
        </details>
      )}
    </section>
  );
}
