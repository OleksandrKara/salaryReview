'use client';

import { useEffect, useState } from 'react';
import type { Language } from '../lib/types';
import { t } from '../lib/i18n';
import { type PieceProviderPay, type PieceSummary, hrs, tcFetch, usd } from '../lib/timecards';

function Line({ label, cents, strong }: { label: string; cents: number; strong?: boolean }) {
  return (
    <div className={`flex items-baseline justify-between gap-3 py-0.5 ${strong ? 'border-t border-zinc-200 pt-2 font-semibold' : ''}`}>
      <dt className="text-zinc-600">{label}</dt>
      <dd className="tabular-nums">{usd(cents)}</dd>
    </div>
  );
}

function Provider({ p, lang }: { p: PieceProviderPay; lang: Language }) {
  const e = p.engine;
  return (
    <div className="rounded-lg border border-zinc-200 p-3">
      <div className="mb-2 flex flex-wrap items-baseline justify-between gap-2">
        <span className="font-medium">{p.name}</span>
        {p.hasTerms && <span className="text-xs text-zinc-500">{(p.percentBasisPoints / 100).toFixed(2)}% · {p.revenueBasis === 'NET' ? t(lang, 'tcTermsNet') : t(lang, 'tcTermsGross')}</span>}
      </div>
      {!p.hasTerms && <p className="text-sm text-amber-800">{t(lang, 'pbPieceNoTerms')}</p>}
      {p.warnings.map((w) => <p key={w} className="mb-1 rounded bg-amber-50 p-2 text-xs text-amber-900">{w}</p>)}
      {e && (
        <dl className="text-sm">
          <Line label={`${t(lang, 'pbPieceRevenue')} (${hrs(e.workedMinutes)} h)`} cents={e.revenueCents} />
          <Line label={t(lang, 'pbPiecePercent')} cents={e.pieceCents} />
          <Line label={t(lang, 'pbPieceDowntime')} cents={e.downtimeCents} />
          <Line label={t(lang, 'pbPieceRest')} cents={e.restCents} />
          <Line label={t(lang, 'pbPieceOvertime')} cents={e.overtimeCents} />
          <Line label={t(lang, 'pbPieceBonus')} cents={e.bonusCents} />
          {e.minimumTopUpCents > 0 && <Line label={t(lang, 'pbPieceMinWage')} cents={e.minimumTopUpCents} />}
          {e.guaranteeTopUpCents > 0 && <Line label={t(lang, 'pbPieceGuarantee')} cents={e.guaranteeTopUpCents} />}
          {p.mealPremiumCents > 0 && <Line label={t(lang, 'pbPieceMeal')} cents={p.mealPremiumCents} />}
          {p.restPremiumCents > 0 && <Line label={t(lang, 'pbPieceRestPrem')} cents={p.restPremiumCents} />}
          <Line label={t(lang, 'pbPieceWages')} cents={p.wagesCents} strong />
          <Line label={t(lang, 'pbPieceTips')} cents={p.tipsCents} />
          <Line label={t(lang, 'pbPieceTotal')} cents={p.totalCents} strong />
        </dl>
      )}
    </div>
  );
}

/** The half-month pay of employees paid a percentage of revenue. Shows nothing when there are none. */
export default function PiecePaySection({ y, m, h, lang }: { y: number; m: number; h: number; lang: Language }) {
  const [data, setData] = useState<PieceSummary | null>(null);
  const [err, setErr] = useState('');
  const q = `year=${y}&month=${m}&half=${h}`;
  useEffect(() => {
    tcFetch<PieceSummary>(`payroll/piece-summary?${q}`).then(setData).catch((e: Error) => setErr(e.message));
  }, [q]);
  if (err) return <div className="text-sm text-red-700">{err}</div>;
  if (!data || data.providers.length === 0) return null;
  return (
    <div className="space-y-2 border-t border-zinc-200 pt-3">
      <h3 className="text-sm font-semibold">{t(lang, 'pbPieceTitle')}</h3>
      {!data.complete && <div className="rounded border border-amber-300 bg-amber-50 p-2 text-sm text-amber-900">{t(lang, 'pbIncomplete')}</div>}
      {data.providers.map((p) => <Provider key={p.providerId} p={p} lang={lang} />)}
      <a href={`/api/timecards/payroll/piece-summary.csv?${q}`} className="inline-flex min-h-[44px] items-center rounded border border-zinc-300 bg-white px-3 text-sm focus:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900">{t(lang, 'tcCsv')}</a>
    </div>
  );
}
