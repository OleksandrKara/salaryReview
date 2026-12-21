import { fmtReq, gapText, progress } from '../lib/growthFormat';
import { t, tf } from '../lib/i18n';
import { InfoTip } from './InfoTip';
import type { GrowthLevel, GrowthMetrics, Language } from '../lib/types';

function basis(key: string, m: GrowthMetrics, language: Language | null): string {
  const d = m.windowDays;
  if (key === 'PACE') return tf(language, 'grBasisPace', { n: m.paceN, d });
  if (key === 'FIXES') return tf(language, 'grBasisFixes', { n: m.bookings, d });
  if (key === 'REDOS') return tf(language, 'grBasisRedos', { d });
  return tf(language, 'grBasisClock', { n: m.days, d });
}

// The requirements of one level with the master's own number next to each limit.
export default function GrowthChecklist({ level, metrics, language = null }: { level: GrowthLevel; metrics: GrowthMetrics; language?: Language | null }) {
  const h = t(language, 'wtHours');
  const m = t(language, 'wtMin');
  return (
    <ul className="flex flex-col gap-3">
      {level.requirements.map((r) => {
        const tone = r.met == null ? 'bg-zinc-300' : r.met ? 'bg-emerald-500' : 'bg-rose-500';
        const text = r.met == null ? 'text-zinc-500' : r.met ? 'text-emerald-700' : 'text-rose-700';
        return (
          <li key={r.key} className="rounded-xl bg-white p-4 ring-1 ring-zinc-200">
            <div className="flex flex-wrap items-baseline justify-between gap-x-3">
              <span className="inline-flex items-center gap-1 text-sm font-medium text-zinc-900">
                {t(language, `grReq_${r.key}` as Parameters<typeof t>[1])}
                {r.key === 'PACE' && <InfoTip text={t(language, 'grAddOnsTip')} label={t(language, 'grPaceTitle')} />}
              </span>
              <span className="text-xs text-zinc-500">{tf(language, 'grLimitMax', { v: fmtReq(r.key, r.limit, h, m) })}</span>
            </div>
            <div className="mt-1 flex items-center gap-2">
              <span className={`text-xl font-semibold tabular-nums ${text}`}>{r.actual == null ? t(language, 'grNeedData') : fmtReq(r.key, r.actual, h, m)}</span>
              {r.met != null && <span className={`text-sm ${text}`} aria-hidden>{r.met ? '✓' : '✗'}</span>}
            </div>
            <p className="mt-0.5 text-xs text-zinc-500">{basis(r.key, metrics, language)}{r.key === 'PACE' ? `. ${t(language, 'grPaceOnly')}` : ''}</p>
            {r.met === false && r.actual != null && <p className="mt-1 text-xs font-medium text-rose-700">{gapText(r, language)}</p>}
            <div className="mt-2 h-1.5 overflow-hidden rounded-full bg-zinc-100" role="presentation">
              <div className={`h-full rounded-full ${tone}`} style={{ width: `${progress(r)}%` }} />
            </div>
          </li>
        );
      })}
    </ul>
  );
}
