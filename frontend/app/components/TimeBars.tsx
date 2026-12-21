import { fmtMinutes } from '../lib/workTimeFormat';
import { monthShort } from '../lib/i18n';
import type { Language } from '../lib/types';

export type BarMonth = { year: number; month: number; value: number | null };

// Minutes per month as plain bars, so a drop from 2.5 hours to 2 hours reads at a glance. Months without data are empty.
// More than 14 months get a year label on January and thinner bars.
export default function TimeBars({ months, language = null, highlight }: { months: BarMonth[]; language?: Language | null; highlight?: { year: number; month: number } }) {
  const max = Math.max(60, ...months.map((m) => m.value ?? 0));
  const dense = months.length > 14;
  return (
    <div className="overflow-x-auto pb-1">
      <ol className={`flex h-40 items-end gap-1 sm:gap-1.5 ${dense ? 'min-w-[640px]' : ''}`} aria-label="time by month">
        {months.map((m) => {
          const on = highlight && highlight.year === m.year && highlight.month === m.month;
          return (
            <li key={`${m.year}-${m.month}`} className="flex h-full min-w-0 flex-1 flex-col items-center justify-end gap-1">
              <span className="text-[10px] tabular-nums leading-none text-zinc-600 sm:text-xs">{m.value == null || dense ? '' : fmtMinutes(m.value, 'h', 'm').replace(' ', '')}</span>
              <div className={`w-full rounded-t ${m.value == null ? 'bg-transparent' : on ? 'bg-zinc-900' : 'bg-zinc-300'}`}
                style={{ height: m.value == null ? 0 : `${Math.max(4, (m.value / max) * 96)}px` }}
                title={m.value == null ? undefined : fmtMinutes(m.value, 'h', 'm')} />
              <span className={`text-[10px] leading-none sm:text-xs ${on ? 'font-semibold text-zinc-900' : 'text-zinc-500'}`}>
                {monthShort(language, m.month - 1)}{dense && m.month === 1 ? ` ${String(m.year).slice(2)}` : ''}
              </span>
            </li>
          );
        })}
      </ol>
    </div>
  );
}
