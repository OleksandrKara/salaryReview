import type { Language } from '../lib/types';
import { t, tf } from '../lib/i18n';
import { type DayView, hhmm } from '../lib/timecards';

const SHORTFALL = ['MEAL_MISSING', 'SECOND_MEAL_MISSING', 'REST_MISSING'];

/** Says why a confirmed day had no break questions, so the approver does not wonder where they went. */
export default function ObviousNote({ lang, day }: { lang: Language; day: DayView }) {
  const o = day.obvious;
  if (!o || (!o.mealPause && o.restsCovered === 0)) return null;
  const all = o.nothingToAsk && (day.workerAnswers ?? []).length === 0 && !day.findings.some((f) => SHORTFALL.includes(f.code));
  return (
    <div className="rounded-md bg-zinc-100 px-2.5 py-2 text-xs text-zinc-700">
      <div className="font-medium">{t(lang, all ? 'tbByTimes' : 'tbPartlyByTimes')}</div>
      {o.mealPause && <div className="tabular-nums">{tf(lang, 'tbMealSeen', { from: hhmm(o.mealPause.start), to: hhmm(o.mealPause.end) })}</div>}
      {o.mealPause && day.date >= '2026-12-16' && (Date.parse(o.mealPause.end) - Date.parse(o.mealPause.start)) / 60000 < 40 && (
        <div className="text-zinc-500">{t(lang, 'tbMealOnly')}</div>
      )}
      {o.restsCovered > 0 && (
        <div className="tabular-nums">
          {tf(lang, 'tbRestSeen', { n: String(o.restsCovered), total: String(o.restsRequired), pauses: o.restPauses.map((p) => `${hhmm(p.start)}-${hhmm(p.end)}`).join(', ') })}
        </div>
      )}
      {o.restPaidMinutes > 0 && <div>{tf(lang, 'tbRestPaid', { min: String(o.restPaidMinutes) })}</div>}
    </div>
  );
}
