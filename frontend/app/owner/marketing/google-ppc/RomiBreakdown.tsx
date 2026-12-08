import type { DivisionResult, RomiBreakdown } from './romi';

const usd = new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD', maximumFractionDigits: 0 });
const days1 = new Intl.NumberFormat('en-US', { maximumFractionDigits: 1 });

function Row({ label, value, minus, strong, note }: { label: string; value: number; minus?: boolean; strong?: boolean; note?: string }) {
  return (
    <div className={`flex items-baseline justify-between gap-3 py-1 ${strong ? 'border-t border-zinc-200 pt-1.5 font-semibold text-zinc-900' : 'text-zinc-700'}`}>
      <dt className="min-w-0">
        {label}
        {note && <span className="block text-[11px] font-normal text-zinc-500">{note}</span>}
      </dt>
      <dd className="shrink-0 tabular-nums">{minus && value !== 0 ? '\u2212' : ''}{usd.format(Math.abs(value))}</dd>
    </div>
  );
}

/** The same steps for one division, or for all of them added up. */
export function DivisionBreakdownView({ r }: { r: DivisionResult }) {
  return (
    <details className="mt-2 text-xs" data-testid="romi-breakdown">
      <summary className="cursor-pointer py-1 font-medium text-zinc-700">Show calculation</summary>
      <dl className="mt-1 text-sm">
        <Row label="Collected and left to collect" value={r.revenue} strong />
        {r.lines.map((l) => <Row key={l.label} label={l.label} value={l.value} minus />)}
        <Row label="Agency fee share" value={r.agency} minus />
        <Row label="Ad spend" value={r.spend} minus />
        <Row label="Left after ad spend" value={r.profit} strong />
        <div className="flex items-baseline justify-between gap-3 pt-1 font-semibold text-zinc-900">
          <dt>ROMI = left after ad spend / ad spend</dt>
          <dd className="tabular-nums">{r.romi === null ? '-' : `${r.romi.toFixed(0)}%`}</dd>
        </div>
      </dl>
      {r.missing.length > 0 && <p className="mt-2 text-amber-700">Not set and not subtracted: {r.missing.join(', ')}.</p>}
    </details>
  );
}

/** "Show calculation" under the ROMI card: the same steps as the formula, so the percentage can be checked by hand. */
export default function RomiBreakdownView({ b }: { b: RomiBreakdown }) {
  return (
    <details className="mt-2 text-xs" data-testid="romi-breakdown">
      <summary className="cursor-pointer py-1 font-medium text-zinc-700">Show calculation</summary>
      <dl className="mt-1 text-sm">
        <Row label="Collected" value={b.collected} />
        <Row label="Left to collect" value={b.left} note="Balances still to pay on procedures already booked" />
        <Row label="Revenue to work with" value={b.revenue} strong />
        <Row label={`Master, ${b.masterPct}% of revenue`} value={b.master} minus />
        <Row label={`Card fee, ${b.squarePct}% of revenue`} value={b.square} minus />
        <Row label={`Materials, ${b.procedures} ${b.procedures === 1 ? 'procedure' : 'procedures'} \u00d7 ${usd.format(b.materialPerProcedure)}`} value={b.materials} minus
          note="One per customer who paid a deposit or has a balance left" />
        <Row label={b.agencyCounted ? `Agency fee, ${usd.format(b.agencyMonthly)} a month \u00d7 ${days1.format(b.periodDays / (365.25 / 12))} months` : 'Agency fee'}
          value={b.agency} minus note={b.agencyMonthly > 0 && !b.agencyCounted ? 'Not counted: this period has no dates' : undefined} />
        <Row label="Profit after costs" value={b.profitAfterCosts} strong />
        <Row label="Ad spend" value={b.spend} minus />
        <Row label="Left after ad spend" value={b.net} strong />
        <div className="flex items-baseline justify-between gap-3 pt-1 font-semibold text-zinc-900">
          <dt>ROMI = left after ad spend / ad spend</dt>
          <dd className="tabular-nums">{b.romi === null ? '\u2014' : `${b.romi.toFixed(0)}%`}</dd>
        </div>
      </dl>
      <p className="mt-2 text-zinc-500">Rent, insurance and other overhead are not included. Change the numbers in ROMI assumptions below.</p>
    </details>
  );
}
