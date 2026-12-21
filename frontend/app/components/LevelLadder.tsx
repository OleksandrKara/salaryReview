import { fmtReq } from '../lib/growthFormat';
import { t, tf } from '../lib/i18n';
import { InfoTip } from './InfoTip';
import type { GrowthLevel, Language } from '../lib/types';

// All five levels side by side as cards: what each asks for, the pay, and the master's own number against every limit.
export default function LevelLadder({ levels, current, language = null }: { levels: GrowthLevel[]; current: number | null; language?: Language | null }) {
  const h = t(language, 'wtHours');
  const m = t(language, 'wtMin');
  return (
    <div>
      <ol className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        {levels.map((l) => {
          const here = current === l.n;
          return (
            <li key={l.n} className={`rounded-xl bg-white p-4 ring-1 ${here ? 'ring-2 ring-zinc-900' : 'ring-zinc-200'}`}>
              <div className="flex items-baseline justify-between gap-2">
                <span className="text-base font-semibold text-zinc-900">{tf(language, 'grLevel', { n: l.n })}</span>
                <span className="text-sm tabular-nums text-zinc-700">{tf(language, 'grRate', { rate: l.rate.toFixed(2) })}</span>
              </div>
              {l.bonusOver != null && l.bonusPer != null && <p className="mt-1 text-xs text-zinc-500">{tf(language, 'grBonus', { per: l.bonusPer, over: l.bonusOver })}</p>}
              <ul className="mt-3 flex flex-col gap-1.5 text-sm">
                {l.requirements.map((r) => (
                  <li key={r.key} className="flex items-baseline justify-between gap-3">
                    <span className="inline-flex items-center gap-1 text-zinc-700">
                      {t(language, `grReq_${r.key}` as Parameters<typeof t>[1])}
                      {r.key === 'PACE' && <InfoTip text={t(language, 'grAddOnsTip')} label={t(language, 'grPaceTitle')} />}
                    </span>
                    <span className="whitespace-nowrap tabular-nums">
                      <span className="text-zinc-900">{tf(language, 'grLimitMax', { v: fmtReq(r.key, r.limit, h, m) })}</span>
                      {r.met != null && <span className={`ml-2 ${r.met ? 'text-emerald-700' : 'text-rose-700'}`} aria-label={r.met ? 'met' : 'not met'}>{r.met ? '✓' : '✗'}</span>}
                    </span>
                  </li>
                ))}
              </ul>
            </li>
          );
        })}
      </ol>
      <p className="mt-2 text-xs text-zinc-500">{t(language, 'grLadderNote')}</p>
    </div>
  );
}
