'use client';

import { useEffect, useState } from 'react';
import type { DepositPanel } from '../../lib/types';
import DepositInvoiceDialog, { day, money } from './DepositInvoiceDialog';

const secondary = 'inline-flex min-h-11 items-center justify-center gap-2 rounded px-4 py-2.5 text-sm ring-1 ring-zinc-300 hover:bg-zinc-50 disabled:opacity-40';

/** The deposit invoice on a procedure lead's card: where it stands, and the button to send one. Not shown where the business does not use them. */
export default function DepositInvoiceSection({ leadId }: { leadId: number }) {
  const [enabled, setEnabled] = useState(false);
  const [panel, setPanel] = useState<DepositPanel | null>(null);
  const [open, setOpen] = useState(false);
  const [version, setVersion] = useState(0);

  useEffect(() => {
    let live = true;
    (async () => {
      try {
        const a = await fetch('/api/leads/deposit-invoice-availability', { cache: 'no-store' });
        const on = a.ok && ((await a.json()) as { enabled?: boolean }).enabled === true;
        if (!live) return;
        setEnabled(on);
        if (!on) return;
        const res = await fetch(`/api/leads/${leadId}/deposit-invoice`, { cache: 'no-store' });
        if (live && res.ok) setPanel((await res.json()) as DepositPanel);
      } catch {
        // the section simply stays quiet
      }
    })();
    return () => { live = false; };
  }, [leadId, version]);

  if (!enabled) return null;
  const latest = panel?.invoices[0] ?? null;
  const status = !latest ? 'No deposit invoice yet'
    : latest.status === 'PAID' ? `Paid ${money(latest.amountCents)}`
      : latest.status === 'UNPAID' || latest.status === 'PARTIALLY_PAID' ? `${money(latest.amountCents)} waiting for payment${latest.createdAt ? `, sent ${day(latest.createdAt)}` : ''}`
        : latest.status === 'CANCELED' ? 'Last invoice cancelled' : 'No deposit invoice yet';

  return (
    <section className="flex min-w-0 flex-col gap-2 rounded-lg p-4 ring-1 ring-zinc-200" data-testid="lead-deposit-invoice">
      <h2 className="text-sm font-semibold text-zinc-900">Deposit invoice</h2>
      <p className="text-sm text-zinc-600">{status}</p>
      <button type="button" className={`${secondary} sm:self-start`} onClick={() => setOpen(true)}>
        {latest && (latest.status === 'UNPAID' || latest.status === 'PARTIALLY_PAID') ? 'Open invoice' : 'Send deposit invoice'}
      </button>
      {open && <DepositInvoiceDialog leadId={leadId} onClose={() => setOpen(false)} onChanged={() => setVersion((v) => v + 1)} />}
    </section>
  );
}
