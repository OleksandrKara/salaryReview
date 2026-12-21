import { fmtMinutes } from '../lib/workTimeFormat';
import { monthShort } from '../lib/i18n';
import type { Language, WorkTimeMonth } from '../lib/types';

// Average manicure time per month as plain bars, so a drop from 2.5 hours to 2 hours reads at a glance. Months without manicures are empty.
export default function ManicureBars({ months, language = null, highlight }: { months: WorkTimeMonth[]; language?: Language | null; highlight?: { year: number; month: number } }) {
  const values = months.map((m) => m.stats.manicure?.avgMin ?? null);
  const max = Math.max(60, ...values.filter((v): v is number => v != null));
  return (
    <ol className="flex h-40 items-end gap-1.5 sm:gap-2" aria-label="manicure time by month">
      {months.map((m, i) => {
        const v = values[i];
        const on = highlight && highlight.year === m.year && highlight.month === m.month;
        return (
          <li key={`${m.year}-${m.month}`} className="flex h-full min-w-0 flex-1 flex-col items-center justify-end gap-1">
            <span className="text-[10px] tabular-nums leading-none text-zinc-600 sm:text-xs">{v == null ? '' : fmtMinutes(v, 'h', 'm').replace(' ', '')}</span>
            <div className={`w-full rounded-t ${v == null ? 'bg-transparent' : on ? 'bg-zinc-900' : 'bg-zinc-300'}`} style={{ height: v == null ? 0 : `${Math.max(4, (v / max) * 96)}px`, maxHeight: '96px' }} />
            <span className={`text-[10px] leading-none sm:text-xs ${on ? 'font-semibold text-zinc-900' : 'text-zinc-500'}`}>{monthShort(language, m.month - 1)}</span>
          </li>
        );
      })}
    </ol>
  );
}
