import Link from 'next/link';
import { serverApi } from '../../lib/serverApi';
import PageHeader from '../../components/PageHeader';
import { t, tf, monthShort } from '../../lib/i18n';
import { fmtMinutes, toneFor, toneText } from '../../lib/workTimeFormat';
import type { WorkTimeStats } from '../../lib/types';
import ManicureBars from '../../components/ManicureBars';
import KindTable from '../../components/KindTable';

type Win = 'month' | '45' | 'all';

// Owner and manager: speed and time use of every hourly (W2) master, for this month, the last 45 days or the last 12 months.
export default async function WorkTimePage({ searchParams }: { searchParams: Promise<{ w?: string }> }) {
  const sp = await searchParams;
  const win: Win = sp.w === '45' || sp.w === 'all' ? sp.w : 'month';
  const me = await serverApi.getMe();
  const lang = me.preferredLanguage;
  const o = await serverApi.getWorkTimeOverview();
  const hh = t(lang, 'wtHours');
  const mm = t(lang, 'wtMin');
  const pick = (p: (typeof o.providers)[number]): WorkTimeStats => (win === 'month' ? p.thisMonth : win === '45' ? p.last45 : p.allTime);
  const tabs: { key: Win; label: string }[] = [
    { key: 'month', label: t(lang, 'wtThisMonth') },
    { key: '45', label: t(lang, 'wtLast45') },
    { key: 'all', label: t(lang, 'wtAllTime') },
  ];

  return (
    <main className="mx-auto max-w-5xl p-4 sm:p-8">
      <PageHeader title={t(lang, 'wtTitle')} role={me.role} language={lang} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
      <p className="mb-5 max-w-3xl text-sm text-zinc-600">{t(lang, 'wtOverviewIntro')}</p>

      <nav className="mb-6 inline-flex rounded-full bg-zinc-100 p-1 text-sm" aria-label="period">
        {tabs.map((tab) => (
          <Link key={tab.key} prefetch={false} href={`/admin/work-time?w=${tab.key}`}
            className={`rounded-full px-4 py-1.5 ${win === tab.key ? 'bg-white font-medium text-zinc-900 shadow-sm' : 'text-zinc-600 hover:text-zinc-900'}`}
            aria-current={win === tab.key ? 'page' : undefined}>
            {tab.label}
          </Link>
        ))}
      </nav>

      {o.providers.length === 0 ? (
        <p className="text-sm text-zinc-500">{t(lang, 'wtNoW2')}</p>
      ) : (
        <div className="flex flex-col gap-6">
          {o.providers.map((p) => {
            const s = pick(p);
            const mani = s.manicure;
            const pedi = s.kinds.find((k) => k.kind === 'PEDICURE');
            const cur = p.months[p.months.length - 1];
            const prevM = p.months[p.months.length - 2];
            const delta = win === 'month' && cur?.stats.manicure && prevM?.stats.manicure ? Math.round(cur.stats.manicure.avgMin - prevM.stats.manicure.avgMin) : null;
            const tiles: { label: string; value: string; sub: string; cls: string }[] = [
              { label: t(lang, 'wtManicure'), value: mani ? fmtMinutes(mani.avgMin, hh, mm) : '-', sub: mani ? `${mani.n} ${t(lang, 'wtServices')}${mani.cleanAvgMin != null ? ` · ${t(lang, 'wtClean')} ${fmtMinutes(mani.cleanAvgMin, hh, mm)}` : ''}` : '', cls: 'text-zinc-900' },
              { label: t(lang, 'wtKind_PEDICURE'), value: pedi ? fmtMinutes(pedi.avgMin, hh, mm) : '-', sub: pedi ? `${pedi.n} ${t(lang, 'wtServices')}` : '', cls: 'text-zinc-900' },
              { label: t(lang, 'wtPrep'), value: s.avgPrepMin == null ? '-' : `${Math.round(s.avgPrepMin)} ${mm}`, sub: t(lang, 'wtTarget').replace('{n}', String(o.prepTarget)), cls: toneText[toneFor(s.avgPrepMin, o.prepTarget)] },
              { label: t(lang, 'wtCleanup'), value: s.avgCleanupMin == null ? '-' : `${Math.round(s.avgCleanupMin)} ${mm}`, sub: t(lang, 'wtTarget').replace('{n}', String(o.cleanupTarget)), cls: toneText[toneFor(s.avgCleanupMin, o.cleanupTarget)] },
              { label: t(lang, 'wtShare'), value: s.appointmentShare == null ? '-' : `${Math.round(s.appointmentShare * 100)}%`, sub: s.paidHoursPerDay == null ? '' : `${s.paidHoursPerDay.toFixed(1)} ${t(lang, 'wtPaidPerDay')}`, cls: 'text-zinc-900' },
            ];
            return (
              <section key={p.providerId} className="rounded-2xl bg-white p-4 ring-1 ring-zinc-200 sm:p-5">
                <div className="flex items-baseline justify-between gap-3">
                  <h2 className="text-base font-semibold text-zinc-900">{p.name}</h2>
                  <span className="text-xs text-zinc-500">{s.days} {t(lang, 'wtDays').toLowerCase()}</span>
                </div>
                <dl className="mt-3 grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-5">
                  {tiles.map((x) => (
                    <div key={x.label} className="rounded-xl bg-zinc-50 p-3">
                      <dt className="text-xs text-zinc-500">{x.label}</dt>
                      <dd className={`mt-1 text-xl font-semibold tabular-nums ${x.cls}`}>{x.value}</dd>
                      <dd className="mt-0.5 text-xs text-zinc-500">{x.sub}</dd>
                    </div>
                  ))}
                </dl>
                <div className="mt-4">
                  <div className="mb-2 flex flex-wrap items-baseline justify-between gap-x-3">
                    <h3 className="text-xs font-medium uppercase tracking-wide text-zinc-500">{t(lang, 'wtTrend')}</h3>
                    {delta != null && prevM && (
                      <span className={`text-xs font-medium tabular-nums ${delta <= 0 ? 'text-emerald-700' : 'text-rose-700'}`}>
                        {tf(lang, 'wtVsPrev', { d: `${delta > 0 ? '+' : ''}${delta}`, month: monthShort(lang, prevM.month - 1) })}
                      </span>
                    )}
                  </div>
                  <ManicureBars months={p.months} language={lang} highlight={win === 'month' && cur ? { year: cur.year, month: cur.month } : undefined} />
                </div>
                {s.kinds.length > 0 && (
                  <details className="mt-3">
                    <summary className="cursor-pointer text-sm font-medium text-zinc-700">{t(lang, 'wtByService')}</summary>
                    <div className="mt-2"><KindTable kinds={s.kinds} language={lang} /></div>
                    <p className="mt-2 text-xs text-zinc-500">{t(lang, 'wtBookedNote')}</p>
                  </details>
                )}
                <details className="mt-3">
                  <summary className="cursor-pointer text-sm font-medium text-zinc-700">{t(lang, 'wtByMonth')}</summary>
                  <div className="mt-2 overflow-x-auto">
                    <table className="w-full min-w-[460px] text-sm tabular-nums">
                      <thead className="text-xs uppercase tracking-wide text-zinc-500">
                        <tr>
                          <th className="px-2 py-1.5 text-left font-medium" />
                          <th className="px-2 py-1.5 text-right font-medium">{t(lang, 'wtManicure')}</th>
                          <th className="px-2 py-1.5 text-right font-medium">{t(lang, 'wtKind_PEDICURE')}</th>
                          <th className="px-2 py-1.5 text-right font-medium">{t(lang, 'wtBeforeShort')}</th>
                          <th className="px-2 py-1.5 text-right font-medium">{t(lang, 'wtAfterShort')}</th>
                          <th className="px-2 py-1.5 text-right font-medium">{t(lang, 'wtDays')}</th>
                        </tr>
                      </thead>
                      <tbody className="divide-y divide-zinc-100">
                        {[...p.months].reverse().filter((m) => m.stats.days > 0 || m.stats.procedures > 0).map((m) => (
                          <tr key={`${m.year}-${m.month}`}>
                            <td className="px-2 py-1.5 text-zinc-700">{monthShort(lang, m.month - 1)} {m.year}</td>
                            <td className="px-2 py-1.5 text-right font-medium">{m.stats.manicure ? fmtMinutes(m.stats.manicure.avgMin, hh, mm) : '-'}</td>
                            <td className="px-2 py-1.5 text-right">{(() => { const pk = m.stats.kinds.find((k) => k.kind === 'PEDICURE'); return pk ? fmtMinutes(pk.avgMin, hh, mm) : '-'; })()}</td>
                            <td className={`px-2 py-1.5 text-right ${toneText[toneFor(m.stats.avgPrepMin, o.prepTarget)]}`}>{m.stats.avgPrepMin == null ? '-' : Math.round(m.stats.avgPrepMin)}</td>
                            <td className={`px-2 py-1.5 text-right ${toneText[toneFor(m.stats.avgCleanupMin, o.cleanupTarget)]}`}>{m.stats.avgCleanupMin == null ? '-' : Math.round(m.stats.avgCleanupMin)}</td>
                            <td className="px-2 py-1.5 text-right text-zinc-500">{m.stats.days}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </details>
              </section>
            );
          })}
        </div>
      )}
    </main>
  );
}
