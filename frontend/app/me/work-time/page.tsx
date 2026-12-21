import { serverApi } from '../../lib/serverApi';
import MonthNav from '../../components/MonthNav';
import PageHeader from '../../components/PageHeader';
import { t, tf, monthName, monthShort } from '../../lib/i18n';
import { fmtMinutes, toneBar, toneFor, toneText } from '../../lib/workTimeFormat';
import ServiceTimeTrend from '../../components/ServiceTimeTrend';
import KindTable from '../../components/KindTable';

function shift(year: number, month: number, by: number) {
  const idx = (month - 1) + by;
  return { year: year + Math.floor(idx / 12), month: ((idx % 12) + 12) % 12 + 1 };
}

// A W2 master's own speed and time use for a month: no levels yet, only her numbers.
export default async function MyWorkTimePage({ searchParams }: { searchParams: Promise<{ year?: string; month?: string }> }) {
  const sp = await searchParams;
  const now = new Date();
  const year = Number(sp.year) || now.getUTCFullYear();
  const month = Number(sp.month) || now.getUTCMonth() + 1;
  const me = await serverApi.getMe();
  const lang = me.preferredLanguage;
  const w = await serverApi.getMyWorkTime(year, month);
  const prev = shift(year, month, -1);
  const next = shift(year, month, 1);
  const hh = t(lang, 'wtHours');
  const mm = t(lang, 'wtMin');
  const s = w.stats;

  return (
    <main className="mx-auto max-w-3xl p-4 sm:p-8">
      <PageHeader title={t(lang, 'wtTitle')} role={me.role} language={lang} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
      {!w.w2 ? (
        <p className="text-sm text-zinc-600">{t(lang, 'wtNotW2')}</p>
      ) : (
        <>
          <div className="-mt-4 mb-6 flex flex-wrap items-center gap-x-4 gap-y-1">
            <h2 className="text-lg font-semibold text-zinc-900">{monthName(lang, month - 1)} {year}</h2>
            <MonthNav base="/me/work-time" year={year} month={month} prev={prev} next={next} language={lang} />
          </div>

          {!s || (s.days === 0 && s.procedures === 0) ? (
            <p className="text-sm text-zinc-500">{t(lang, 'wtNoData')}</p>
          ) : (
            <div className="flex flex-col gap-4">
              <section className="rounded-2xl bg-white p-5 ring-1 ring-zinc-200">
                <h3 className="text-sm font-medium text-zinc-500">{t(lang, 'wtAvgManicureCard')}</h3>
                {s.manicure ? (
                  <>
                    <div className="mt-2 flex flex-wrap items-baseline gap-x-3 gap-y-1">
                      <span className="text-5xl font-semibold tabular-nums text-zinc-900">{fmtMinutes(s.manicure.avgMin, hh, mm)}</span>
                      <span className="text-sm text-zinc-500">{s.manicure.n} {t(lang, 'wtServices')}</span>
                    </div>
                    {s.manicure.cleanAvgMin != null && (
                      <p className="mt-1 text-sm text-zinc-700">{t(lang, 'wtClean')}: <b className="tabular-nums">{fmtMinutes(s.manicure.cleanAvgMin, hh, mm)}</b></p>
                    )}
                    {w.last12?.manicure && (
                      <p className="mt-1 text-sm text-zinc-700">{t(lang, 'wtLast12')}: <b className="tabular-nums">{fmtMinutes(w.last12.manicure.avgMin, hh, mm)}</b></p>
                    )}
                    <p className="mt-2 text-xs text-zinc-500">{t(lang, 'wtManicureHint')}</p>
                  </>
                ) : (
                  <p className="mt-2 text-sm text-zinc-500">{t(lang, 'wtNoData')}</p>
                )}
              </section>

              <section className="rounded-2xl bg-white p-5 ring-1 ring-zinc-200">
                <h3 className="mb-3 text-sm font-medium text-zinc-500">{t(lang, 'wtTrend')}</h3>
                <ServiceTimeTrend months={w.history} language={lang} highlight={{ year, month }} />
              </section>

              <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
                {[
                  { label: t(lang, 'wtPrep'), value: s.avgPrepMin, target: w.prepTarget, hint: t(lang, 'wtPrepHint') },
                  { label: t(lang, 'wtCleanup'), value: s.avgCleanupMin, target: w.cleanupTarget, hint: t(lang, 'wtCleanupHint') },
                ].map((c) => {
                  const tone = toneFor(c.value, c.target);
                  return (
                    <section key={c.label} className="rounded-2xl bg-white p-5 ring-1 ring-zinc-200">
                      <h3 className="text-sm font-medium text-zinc-500">{c.label}</h3>
                      <div className="mt-2 flex items-baseline gap-2">
                        <span className={`text-4xl font-semibold tabular-nums ${toneText[tone]}`}>{c.value == null ? '-' : Math.round(c.value)}</span>
                        <span className="text-sm text-zinc-500">{mm}</span>
                      </div>
                      <p className="mt-1 text-xs font-medium text-zinc-700">{tf(lang, 'wtTarget', { n: c.target })}</p>
                      <p className="mt-1 text-xs text-zinc-500">{c.hint}</p>
                    </section>
                  );
                })}
              </div>

              {s.appointmentShare != null && (
                <section className="rounded-2xl bg-white p-5 ring-1 ring-zinc-200">
                  <h3 className="text-sm font-medium text-zinc-500">{t(lang, 'wtShare')}</h3>
                  <div className="mt-2 flex items-baseline gap-2">
                    <span className="text-4xl font-semibold tabular-nums text-zinc-900">{Math.round(s.appointmentShare * 100)}%</span>
                    {s.paidHoursPerDay != null && <span className="text-sm text-zinc-500">{s.paidHoursPerDay.toFixed(1)} {t(lang, 'wtPaidPerDay')}</span>}
                  </div>
                  <div className="mt-3 h-2 overflow-hidden rounded-full bg-zinc-100" role="img" aria-label={`${Math.round(s.appointmentShare * 100)}%`}>
                    <div className="h-full rounded-full bg-emerald-500" style={{ width: `${Math.round(s.appointmentShare * 100)}%` }} />
                  </div>
                  <p className="mt-2 text-xs text-zinc-500">{t(lang, 'wtShareHint')}</p>
                </section>
              )}
            </div>
          )}

          {s && s.kinds.length > 0 && (
            <section className="mt-8">
              <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(lang, 'wtByService')}: {monthName(lang, month - 1)}</h2>
              <div className="rounded-xl bg-white p-3 ring-1 ring-zinc-200"><KindTable kinds={s.kinds} language={lang} /></div>
            </section>
          )}
          {w.last12 && w.last12.kinds.length > 0 && (
            <section className="mt-8">
              <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(lang, 'wtByService')}: {t(lang, 'wtLast12')}</h2>
              <div className="rounded-xl bg-white p-3 ring-1 ring-zinc-200"><KindTable kinds={w.last12.kinds} language={lang} /></div>
              <p className="mt-2 text-xs text-zinc-500">{t(lang, 'wtBookedNote')}</p>
            </section>
          )}

          <section className="mt-8">
            <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(lang, 'wtMonths')}</h2>
            <div className="overflow-x-auto rounded-xl bg-white ring-1 ring-zinc-200">
              <table className="w-full min-w-[420px] text-sm">
                <thead className="text-xs uppercase tracking-wide text-zinc-500">
                  <tr>
                    <th className="px-3 py-2 text-left font-medium" />
                    <th className="px-3 py-2 text-right font-medium">{t(lang, 'wtManicure')}</th>
                    <th className="px-3 py-2 text-right font-medium">{t(lang, 'wtPrep')}</th>
                    <th className="px-3 py-2 text-right font-medium">{t(lang, 'wtCleanup')}</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-zinc-100 tabular-nums">
                  {[...w.history].reverse().map((m) => (
                    <tr key={`${m.year}-${m.month}`}>
                      <td className="px-3 py-2 text-zinc-700">{monthShort(lang, m.month - 1)} {m.year}</td>
                      <td className="px-3 py-2 text-right">{m.stats.manicure ? fmtMinutes(m.stats.manicure.avgMin, hh, mm) : '-'}</td>
                      <td className={`px-3 py-2 text-right ${toneText[toneFor(m.stats.avgPrepMin, w.prepTarget)]}`}>{m.stats.avgPrepMin == null ? '-' : Math.round(m.stats.avgPrepMin)}</td>
                      <td className={`px-3 py-2 text-right ${toneText[toneFor(m.stats.avgCleanupMin, w.cleanupTarget)]}`}>{m.stats.avgCleanupMin == null ? '-' : Math.round(m.stats.avgCleanupMin)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>

          {w.days.length > 0 && (
            <section className="mt-8">
              <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(lang, 'wtDays')}</h2>
              <ul className="divide-y divide-zinc-100 overflow-hidden rounded-xl bg-white ring-1 ring-zinc-200">
                {w.days.map((d) => (
                  <li key={d.date} className="grid grid-cols-[5.5rem_1fr_1fr_4rem] items-center gap-2 px-4 py-2.5 text-sm tabular-nums">
                    <span className="text-zinc-700">{new Date(`${d.date}T12:00:00`).toLocaleDateString(lang === 'RU' ? 'ru-RU' : 'en-US', { month: 'short', day: 'numeric', weekday: 'short' })}</span>
                    <span className="flex items-center gap-1.5">
                      <span className={`h-2 w-2 rounded-full ${toneBar[toneFor(d.prepMin, w.prepTarget)]}`} aria-hidden />
                      <span className="text-zinc-500">{t(lang, 'wtBeforeShort')}</span> {d.prepMin}
                    </span>
                    <span className="flex items-center gap-1.5">
                      <span className={`h-2 w-2 rounded-full ${toneBar[toneFor(d.cleanupMin, w.cleanupTarget)]}`} aria-hidden />
                      <span className="text-zinc-500">{t(lang, 'wtAfterShort')}</span> {d.cleanupMin}
                    </span>
                    <span className="text-right text-zinc-900">{fmtMinutes(d.paidMin, hh, mm)}</span>
                  </li>
                ))}
              </ul>
            </section>
          )}
        </>
      )}
    </main>
  );
}
