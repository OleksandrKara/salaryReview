'use client';

import { useState } from 'react';
import { api } from '../../../lib/api';
import type { DivisionAssumptions, DivisionReport, DivisionRow, Margins } from '../../../lib/types';
import { divisionResults, roundToSum, totalResult, type DivisionResult } from './romi';

const usd0 = new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD', maximumFractionDigits: 0 });
const usd2 = new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD', minimumFractionDigits: 2, maximumFractionDigits: 2 });
const money = (n: number) => usd0.format(Math.round(n) || 0);

export function DivisionSwitch({ divisions, value, onChange, disabled }: { divisions: { key: string; name: string }[]; value: string | null; onChange: (key: string | null) => void; disabled?: boolean }) {
  const options = [{ key: null as string | null, name: 'All' }, ...divisions.map((d) => ({ key: d.key as string | null, name: d.name }))];
  return (
    <div className="flex w-full max-w-md gap-1 rounded-xl bg-zinc-100 p-1" role="group" aria-label="Division">
      {options.map((o) => (
        <button key={o.key ?? 'all'} type="button" disabled={disabled} aria-pressed={value === o.key} onClick={() => onChange(o.key)}
          className={`min-h-[40px] min-w-0 flex-1 truncate rounded-lg px-3 text-sm font-medium ${value === o.key ? 'bg-white text-zinc-900 shadow-sm ring-1 ring-zinc-200' : 'text-zinc-600'}`}>
          {o.name}
        </button>
      ))}
    </div>
  );
}

function Verdict({ r, costs }: { r: DivisionResult; costs: boolean }) {
  const [text, tone] = !costs ? ['Set costs below', 'bg-amber-50 text-amber-800']
    : r.spend <= 0 ? ['No ad spend', 'bg-zinc-100 text-zinc-600']
    : r.profit > 0 ? [r.missing.length ? '✓ Pays back (costs incomplete)' : '✓ Pays back', 'bg-emerald-50 text-emerald-800']
      : ['✕ Not paying back', 'bg-red-50 text-red-800'];
  return <span className={`inline-block rounded-full px-2 py-0.5 text-[11px] font-medium leading-snug ${tone}`}>{text}</span>;
}

function Trend({ now, before }: { now: number | null; before: number | null | undefined }) {
  if (before === undefined) return null;
  if (now === null || before === null) return <div className="text-[11px] text-zinc-400">no spend to compare</div>;
  const diff = now - before;
  const arrow = Math.abs(diff) < 0.005 ? '→ same as' : diff > 0 ? '▲ up from' : '▼ down from';
  return <div className={`text-[11px] ${Math.abs(diff) < 0.005 ? 'text-zinc-500' : diff > 0 ? 'text-emerald-700' : 'text-red-700'}`}>{arrow} {signed(before)}</div>;
}

const signed = (n: number) => `${n < 0 ? '-' : ''}${usd2.format(Math.abs(n))}`;
const times = (n: number | null) => (n === null ? '-' : `${n.toFixed(2)}x`);
const pct = (n: number | null) => (n === null ? '-' : `${n.toFixed(0)}%`);

export function ByDivision({ report, margins, periodDays, selected, comparing = false }: { report: DivisionReport; margins: Margins | null; periodDays: number; selected: string | null; comparing?: boolean }) {
  const input = (rows: DivisionRow[], which: 'current' | 'previous') => rows.map((d) => ({ key: d.key, figures: d[which] ?? d.current, assumptions: d.assumptions }));
  const results = divisionResults(input(report.divisions, 'current'), margins, periodDays);
  const previous = report.previousFrom ? divisionResults(input(report.divisions, 'previous'), margins, periodDays) : null;
  const total = totalResult(results);
  // The same figures with the money still to collect added (and its costs), for "what this ad money will bring".
  const ahead = divisionResults(input(report.divisions, 'current'), margins, periodDays, true);
  const totalAhead = totalResult(ahead);
  const profitAhead = roundToSum(ahead.map((r) => r.profit));
  const left = roundToSum(report.divisions.map((d) => d.current.left));
  const beforeTotal = previous ? totalResult(previous) : null;
  // Rows are rounded so that each column adds up to its total.
  const spend = roundToSum(results.map((r) => r.spend));
  const revenue = roundToSum(results.map((r) => r.revenue));
  const profit = roundToSum(results.map((r) => r.profit));
  const rows = [
    ...results.map((r, i) => ({ r, a: ahead[i], name: report.divisions[i].name, spend: spend[i], revenue: revenue[i], profit: profit[i], left: left[i], profitAhead: profitAhead[i], before: previous ? previous[i].perDollar : undefined })),
    { r: total, a: totalAhead, name: 'Total', spend: Math.round(total.spend), revenue: Math.round(total.revenue), profit: Math.round(total.profit), left: left.reduce((t, v) => t + v, 0), profitAhead: profitAhead.reduce((t, v) => t + v, 0), before: beforeTotal ? beforeTotal.perDollar : undefined },
  ];
  const missing = report.divisions.map((d, i) => (results[i].missing.length ? `${d.name}: ${results[i].missing.join(', ')}` : null)).filter(Boolean);
  const mismatch = report.divisions.reduce((t, d) => t + d.current.campaignMismatch, 0);
  const th = 'px-2 py-2 text-right font-medium';
  const td = 'px-2 py-2 text-right tabular-nums';
  // No profit or percentage until the business has saved its costs (the same rule as the ROMI card).
  const costs = margins !== null;
  const per = (r: DivisionResult) => (!costs || r.perDollar === null ? '-' : signed(r.perDollar));
  const profitTone = (r: DivisionResult) => (!costs || r.spend <= 0 ? 'text-zinc-900' : r.profit > 0 ? 'text-emerald-700' : 'text-red-700');

  return (
    <section aria-label="By division">
      <h2 className="text-sm font-semibold text-zinc-900">By division</h2>
      <p className="mb-2 mt-0.5 text-xs text-zinc-500">Where the ad money comes back. The first figures count money already collected; the last ones add what is still left to collect on procedures and courses already booked, with its costs.</p>
      <ul className="space-y-2 lg:hidden">
        {rows.map(({ r, a, name, ...x }) => (
          <li key={r.key} className={`rounded-xl p-3 ring-1 ${r.key === 'ALL' ? 'bg-zinc-50 ring-zinc-300' : selected === r.key ? 'bg-white ring-2 ring-zinc-900' : 'bg-white ring-zinc-200'}`}>
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="text-sm font-semibold text-zinc-900">{name}</span>
              <Verdict r={r} costs={costs} />
            </div>
            <div className="mt-2 flex items-start justify-between gap-3">
              <div>
                <div className="text-xs text-zinc-500">Profit after costs</div>
                <div className={`text-xl font-semibold tabular-nums ${profitTone(r)}`}>{costs ? money(x.profit) : '-'}</div>
              </div>
              <div className="text-right">
                <div className="text-xs text-zinc-500">Profit per $1 of ads</div>
                <div className="text-xl font-semibold tabular-nums text-zinc-900">{per(r)}</div>
                {costs && <Trend now={r.perDollar} before={x.before} />}
              </div>
            </div>
            <dl className="mt-2 grid grid-cols-3 gap-2 text-xs">
              {[['Spend', money(x.spend)], ['Leads', String(r.leads)], ['Paying', String(r.payers)], ['Revenue', money(x.revenue)],
                ['CAC', r.cac === null ? '-' : money(r.cac)], ['ROAS', times(r.roas)], ['ROMI', pct(costs ? r.romi : null)]].map(([label, value]) => (
                <div key={label}><dt className="text-zinc-500">{label}</dt><dd className="font-medium tabular-nums text-zinc-900">{value}</dd></div>
              ))}
            </dl>
            <div className="mt-2 flex items-start justify-between gap-3 rounded-lg bg-zinc-50 p-2" data-testid="with-left">
              <div>
                <div className="text-xs text-zinc-500">Profit with left to collect</div>
                <div className={`text-lg font-semibold tabular-nums ${profitTone(a)}`}>{costs ? money(x.profitAhead) : '-'}</div>
              </div>
              <dl className="grid grid-cols-2 gap-3 text-right text-xs">
                <div><dt className="text-zinc-500">Left to collect</dt><dd className="font-medium tabular-nums text-zinc-900">{money(x.left)}</dd></div>
                <div><dt className="text-zinc-500">ROMI with left</dt><dd className="font-medium tabular-nums text-zinc-900">{pct(costs ? a.romi : null)}</dd></div>
              </dl>
            </div>
          </li>
        ))}
      </ul>
      <div className="hidden rounded-xl bg-white ring-1 ring-zinc-200 lg:block">
        <table className="w-full text-left text-sm">
          <thead className="bg-zinc-50 text-[11px] uppercase tracking-wide text-zinc-500">
            <tr>
              <th className="px-2 py-2 font-medium">Division</th>
              <th className={th}>Spend</th><th className={th}>Leads</th><th className={th}>Paying customers</th><th className={th}>Revenue</th>
              <th className={th}>CAC</th><th className={th}>ROAS</th><th className={th}>ROMI</th><th className={th}>Profit after costs</th><th className={th}>Profit per $1 of ads</th>
              <th className={th}>Left to collect</th><th className={th}>Profit with left to collect</th><th className={th}>ROMI with left</th>
            </tr>
          </thead>
          <tbody>
            {rows.map(({ r, a, name, ...x }) => (
              <tr key={r.key} className={`border-t align-top ${r.key === 'ALL' ? 'border-zinc-300 bg-zinc-50 font-semibold' : selected === r.key ? 'border-zinc-100 bg-amber-50/60' : 'border-zinc-100'}`}>
                <td className="px-2 py-2"><div className="font-medium text-zinc-900">{name}</div><Verdict r={r} costs={costs} /></td>
                <td className={td}>{money(x.spend)}</td>
                <td className={td}>{r.leads}</td>
                <td className={td}>{r.payers}</td>
                <td className={td}>{money(x.revenue)}</td>
                <td className={td}>{r.cac === null ? '-' : money(r.cac)}</td>
                <td className={td}>{times(r.roas)}</td>
                <td className={td}>{pct(costs ? r.romi : null)}</td>
                <td className={`${td} font-semibold ${profitTone(r)}`}>{costs ? money(x.profit) : '-'}</td>
                <td className={td}>{per(r)}{costs && <Trend now={r.perDollar} before={x.before} />}</td>
                <td className={td}>{money(x.left)}</td>
                <td className={`${td} font-semibold ${profitTone(a)}`}>{costs ? money(x.profitAhead) : '-'}</td>
                <td className={td}>{pct(costs ? a.romi : null)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <div className="mt-2 space-y-1 text-xs text-zinc-500">
        <p>
          Profit after costs = revenue minus the costs below, the agency fee ({money(margins?.agencyMonthly ?? 0)} a month, shared by ad spend{periodDays === 0 ? ', not charged for All time' : ''}) and the ad spend.
          {report.previousFrom ? ` Compared with ${report.previousFrom} to ${report.previousTo}; those leads have had more time to pay.` : comparing ? ' Loading the comparison with the previous period.' : ' No comparison without a dated period.'}
        </p>
        {missing.length > 0 && <p className="text-amber-700">Not set, so profit looks higher than it is. {missing.join('. ')}.</p>}
        {report.unmatched && report.unmatched.allCount > 0 && (
          <p className="text-amber-700" data-testid="stripe-unmatched">
            Academy note. Stripe payments not matched to a lead: {report.unmatched.count}, {money(report.unmatched.amount)} in this period ({report.unmatched.allCount}, {money(report.unmatched.allAmount)} all time). They are not counted for anyone.
          </p>
        )}
        {mismatch > 0 && <p>{mismatch} {mismatch === 1 ? 'lead came' : 'leads came'} from a campaign of one division and {mismatch === 1 ? 'is' : 'are'} counted in another. A lead is Academy when it is tagged Academy in the CRM or has paid in Stripe.</p>}
      </div>
    </section>
  );
}

export function CampaignDivisions({ report, isOwner, onChanged }: { report: DivisionReport; isOwner: boolean; onChanged: () => Promise<void> }) {
  const [busy, setBusy] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);

  async function assign(campaignId: number, value: string) {
    setBusy(campaignId);
    setError(null);
    try {
      await api.assignCampaignDivision(campaignId, value === 'auto' ? null : value);
      await onChanged();
    } catch {
      setError('Could not save. Try again in a moment.');
    } finally {
      setBusy(null);
    }
  }

  const nameOf = (key: string) => report.divisions.find((d) => d.key === key)?.name ?? key;
  const row = (c: DivisionReport['campaigns'][number]) => (
    <li key={c.campaignId} className="flex flex-wrap items-center justify-between gap-2 py-2">
      <span className="min-w-0 flex-1 basis-48 break-words text-zinc-900">{c.name}
        <span className="ml-2 tabular-nums text-zinc-500">{money(c.spend)}</span>
        {c.auto && <span className="ml-2 rounded bg-zinc-100 px-1.5 py-0.5 text-[10px] uppercase tracking-wide text-zinc-500">auto</span>}
      </span>
      {isOwner && (
        <select aria-label={`Division of ${c.name}`} value={c.auto ? 'auto' : c.division} disabled={busy !== null} onChange={(e) => assign(c.campaignId, e.target.value)}
          className="min-h-[36px] rounded-lg border border-zinc-300 bg-white px-2 text-base text-zinc-900 sm:text-xs">
          <option value="auto">Auto{c.auto ? `: ${nameOf(c.division)}` : ''}</option>
          {report.divisions.map((d) => <option key={d.key} value={d.key}>{d.name}</option>)}
        </select>
      )}
    </li>
  );
  const quiet = report.campaigns.filter((c) => c.spend <= 0);

  return (
    <details className="rounded-xl bg-white p-3 text-xs ring-1 ring-zinc-200">
      <summary className="cursor-pointer text-sm font-medium text-zinc-900">
        Campaigns in each division
        <span className="ml-2 text-xs font-normal text-zinc-500">{report.divisions.map((d) => `${d.name} ${report.campaigns.filter((c) => c.division === d.key && c.spend > 0).length}`).join(', ')}</span>
      </summary>
      {report.divisions.map((d) => {
        const list = report.campaigns.filter((c) => c.division === d.key && c.spend > 0);
        return (
          <div key={d.key} className="mt-3">
            <h3 className="font-semibold text-zinc-800">{d.name}</h3>
            {list.length === 0 ? <p className="mt-1 text-zinc-500">No campaign spent in this period.</p> : <ul className="divide-y divide-zinc-100">{list.map(row)}</ul>}
          </div>
        );
      })}
      {quiet.length > 0 && (
        <details className="mt-3">
          <summary className="cursor-pointer text-zinc-700">Campaigns without spend in this period ({quiet.length})</summary>
          <ul className="divide-y divide-zinc-100">{quiet.map((c) => row({ ...c, name: `${c.name} (${nameOf(c.division)})` }))}</ul>
        </details>
      )}
      {error && <p role="alert" className="mt-2 text-red-700">{error}</p>}
    </details>
  );
}

const FIELDS: { key: keyof Omit<DivisionAssumptions, 'updatedBy'>; label: string }[] = [
  { key: 'processingPct', label: 'Stripe fee (% of payment)' },
  { key: 'processingFixed', label: 'Stripe fee per payment ($)' },
  { key: 'materialPerStudent', label: 'Materials / kit per student ($)' },
  { key: 'instructorPct', label: 'Instructor share (% of revenue)' },
];

export function DivisionCosts({ division, onSaved }: { division: DivisionRow; onSaved: () => Promise<void> }) {
  const a = division.assumptions;
  const text = (v: number | null | undefined) => (v === null || v === undefined ? '' : String(v));
  const initial = () => Object.fromEntries(FIELDS.map((f) => [f.key, text(a?.[f.key])])) as Record<string, string>;
  const [open, setOpen] = useState(false);
  const [values, setValues] = useState<Record<string, string>>(initial);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const valid = FIELDS.every((f) => values[f.key] === '' || (Number.isFinite(Number(values[f.key])) && Number(values[f.key]) >= 0));
  const show = (v: number | null | undefined, format: (n: number) => string) => (v === null || v === undefined ? 'not set' : format(v));

  async function save() {
    setBusy(true);
    setError(null);
    try {
      const body = Object.fromEntries(FIELDS.map((f) => [f.key, values[f.key] === '' ? null : Number(values[f.key])])) as unknown as DivisionAssumptions;
      await api.saveDivisionAssumptions(division.key, body);
      await onSaved();
      setOpen(false);
    } catch {
      setError('Could not save. Check the numbers and try again.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="mt-3 rounded-xl bg-zinc-50 px-3 py-2 text-xs text-zinc-600">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="min-w-0 break-words">
          {division.name} assumptions{a?.updatedBy === 'estimate' ? ' (estimates)' : ''}: Stripe {show(a?.processingPct, (n) => `${n}%`)} + {show(a?.processingFixed, (n) => usd2.format(n))} per payment,
          kit per student {show(a?.materialPerStudent, usd0.format)}, instructor {show(a?.instructorPct, (n) => `${n}%`)}
        </span>
        <button type="button" onClick={() => { setValues(initial()); setOpen((v) => !v); }} aria-expanded={open} className="min-h-[36px] rounded-lg bg-white px-3 py-1.5 text-xs font-medium text-zinc-800 ring-1 ring-zinc-200">
          {open ? 'Close' : 'Edit'}
        </button>
      </div>
      {open && (
        <div className="mt-3 space-y-3">
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
            {FIELDS.map((f) => (
              <label key={f.key} className="block text-xs text-zinc-600" htmlFor={`${division.key}-${f.key}`}>{f.label}
                <input id={`${division.key}-${f.key}`} inputMode="decimal" placeholder="not set" value={values[f.key]} onChange={(e) => setValues({ ...values, [f.key]: e.target.value })}
                  className="mt-1 w-full rounded-lg border border-zinc-300 px-3 py-2 text-base text-zinc-900 sm:text-sm" />
              </label>
            ))}
          </div>
          <p className="text-zinc-500">Leave a field empty when you do not know it: it shows as not set. The Stripe rate is an estimate for US cards; Affirm, Klarna and bank payments cost differently.</p>
          {error && <p role="alert" className="text-red-700">{error}</p>}
          <button type="button" onClick={save} disabled={!valid || busy} className="min-h-[40px] rounded-lg bg-zinc-900 px-4 py-2 text-sm font-medium text-white disabled:opacity-50">Save</button>
        </div>
      )}
    </div>
  );
}
