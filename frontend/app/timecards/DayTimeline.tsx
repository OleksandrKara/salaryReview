import type { Language } from '../lib/types';
import { t, tf } from '../lib/i18n';
import { fmt12 } from '../lib/timecards';
import { type Row, clock, duration, stretches } from './blocks';

// Paid stretches as solid bars, the unpaid pauses between them as the space left over.
export default function DayTimeline({ lang, rows }: { lang: Language; rows: Row[] }) {
  const work = stretches(rows);
  const paid = work.reduce((n, s) => n + s.to - s.from, 0);
  if (work.length === 0) return <p className="text-sm font-medium">{t(lang, 'tbPaid')}: 0:00</p>;
  const from = work[0].from;
  const span = work[work.length - 1].to - from;
  const pauses = work.slice(1).map((s, i) => ({ from: work[i].to, to: s.from }));
  return (
    <div className="flex min-w-0 flex-col gap-1">
      <div className="flex items-baseline justify-between gap-2">
        <span className="text-sm font-medium tabular-nums">{t(lang, 'tbPaid')}: {duration(paid)}</span>
        <span className="text-xs tabular-nums text-zinc-500">{fmt12(clock(from))} - {fmt12(clock(from + span))}</span>
      </div>
      <div aria-hidden className="relative h-5 w-full overflow-hidden rounded bg-[repeating-linear-gradient(135deg,#f4f4f5_0_5px,#e4e4e7_5px_10px)]">
        {work.map((s) => (
          <div key={s.from} className="absolute inset-y-0 bg-zinc-900" style={{ left: `${((s.from - from) / span) * 100}%`, width: `${((s.to - s.from) / span) * 100}%` }} />
        ))}
      </div>
      <ul className="flex flex-wrap gap-x-3 text-xs tabular-nums text-zinc-500">
        {pauses.map((p) => (
          <li key={p.from}>{tf(lang, 'tbPause', { from: fmt12(clock(p.from)), to: fmt12(clock(p.to)), len: duration(p.to - p.from) })}</li>
        ))}
      </ul>
    </div>
  );
}
