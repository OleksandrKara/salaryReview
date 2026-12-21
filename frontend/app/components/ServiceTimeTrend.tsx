'use client';

import { useId, useMemo, useState } from 'react';
import TimeBars from './TimeBars';
import { fmtMinutes } from '../lib/workTimeFormat';
import { monthShort, t, tf } from '../lib/i18n';
import type { Language, WorkTimeKind, WorkTimeMonth } from '../lib/types';

type Period = '12' | 'all';

const value = (k: WorkTimeKind | undefined, withOverhead: boolean): number | null => (k ? (withOverhead ? k.allInAvgMin : k.avgMin) : null);

// The month-by-month time of one kind of service. Manicure and "with prep and cleanup" are the defaults, because that is the time pay and levels
// are judged on; the service, the period and the prep switch are the viewer's to change.
export default function ServiceTimeTrend({ months, language = null, highlight }: { months: WorkTimeMonth[]; language?: Language | null; highlight?: { year: number; month: number } }) {
  const id = useId();
  const h = t(language, 'wtHours');
  const m = t(language, 'wtMin');
  const [period, setPeriod] = useState<Period>('12');
  const [withOverhead, setWithOverhead] = useState(true);

  const shown = useMemo(() => (period === '12' ? months.slice(-12) : months), [months, period]);
  // Every kind she was paid for in the whole history, most services first, so the list does not change with the period.
  const kinds = useMemo(() => {
    const total = new Map<string, number>();
    for (const mo of months) for (const k of mo.stats.kinds) total.set(k.kind, (total.get(k.kind) ?? 0) + k.n);
    return [...total.entries()].sort((a, b) => b[1] - a[1]).map(([kind, n]) => ({ kind, n }));
  }, [months]);
  const [kind, setKind] = useState<string>(() => (kinds.some((k) => k.kind === 'MANICURE') ? 'MANICURE' : kinds[0]?.kind ?? 'MANICURE'));

  const bars = shown.map((mo) => ({ year: mo.year, month: mo.month, value: value(mo.stats.kinds.find((k) => k.kind === kind), withOverhead) }));
  let sum = 0;
  let count = 0;
  for (const mo of shown) {
    const k = mo.stats.kinds.find((x) => x.kind === kind);
    const v = value(k, withOverhead);
    if (k && v != null) { sum += v * k.n; count += k.n; }
  }
  const avg = count > 0 ? sum / count : null;
  const withData = bars.filter((b) => b.value != null);
  const last = withData[withData.length - 1];
  const prev = withData[withData.length - 2];
  const delta = last && prev ? Math.round(last.value! - prev.value!) : null;

  const seg = (on: boolean) => `rounded-full px-3 py-1.5 text-sm ${on ? 'bg-white font-medium text-zinc-900 shadow-sm' : 'text-zinc-600 hover:text-zinc-900'}`;

  return (
    <div>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-2">
        <label htmlFor={`${id}-kind`} className="sr-only">{t(language, 'wtKindCol')}</label>
        <select id={`${id}-kind`} value={kind} onChange={(e) => setKind(e.target.value)}
          className="min-h-[40px] rounded-lg border border-zinc-300 bg-white px-3 py-1.5 text-sm text-zinc-900">
          {kinds.map((k) => (
            <option key={k.kind} value={k.kind}>{t(language, `wtKind_${k.kind}` as Parameters<typeof t>[1])} ({k.n})</option>
          ))}
        </select>
        <div className="inline-flex rounded-full bg-zinc-100 p-1" role="group" aria-label="period">
          <button type="button" className={seg(period === '12')} aria-pressed={period === '12'} onClick={() => setPeriod('12')}>{t(language, 'wtLast12Short')}</button>
          <button type="button" className={seg(period === 'all')} aria-pressed={period === 'all'} onClick={() => setPeriod('all')}>{t(language, 'wtAllTimeShort')}</button>
        </div>
      </div>

      <label htmlFor={`${id}-overhead`} className="mt-3 flex cursor-pointer items-start gap-2.5 text-sm text-zinc-800">
        <input id={`${id}-overhead`} type="checkbox" checked={withOverhead} onChange={(e) => setWithOverhead(e.target.checked)} className="mt-0.5 h-5 w-5 rounded border-zinc-300" />
        <span>
          <span className="font-medium">{t(language, 'wtWithOverhead')}</span>
          <span className="block text-xs text-zinc-500">{withOverhead ? t(language, 'wtWithOverheadHint') : t(language, 'wtWithoutOverheadHint')}</span>
        </span>
      </label>

      <div className="mt-4 flex flex-wrap items-baseline gap-x-3 gap-y-1">
        <span className="text-3xl font-semibold tabular-nums text-zinc-900">{avg == null ? '-' : fmtMinutes(avg, h, m)}</span>
        <span className="text-sm text-zinc-500">{period === '12' ? t(language, 'wtLast12') : t(language, 'wtAllTime')}</span>
        {delta != null && prev && (
          <span className={`text-xs font-medium tabular-nums ${delta <= 0 ? 'text-emerald-700' : 'text-rose-700'}`}>
            {tf(language, 'wtVsPrev', { d: `${delta > 0 ? '+' : ''}${delta}`, month: monthShort(language, prev.month - 1) })}
          </span>
        )}
      </div>
      <div className="mt-3">
        {withData.length === 0 ? <p className="text-sm text-zinc-500">{t(language, 'wtNoData')}</p> : <TimeBars months={bars} language={language} highlight={highlight} />}
      </div>
    </div>
  );
}
