import { serverApi } from '../../lib/serverApi';
import MonthNav from '../../components/MonthNav';
import PageHeader from '../../components/PageHeader';
import { t, tf, monthName } from '../../lib/i18n';

function shift(year: number, month: number, by: number) {
  const idx = (month - 1) + by;
  return { year: year + Math.floor(idx / 12), month: ((idx % 12) + 12) % 12 + 1 };
}

const pct = (v: number | null) => (v == null ? '-' : `${Math.round(v * 100)}%`);

// A master's own quality for a month: fixes and redos (a fix is up to an hour, more is a redo) and her client retention.
export default async function MyQualityPage({ searchParams }: { searchParams: Promise<{ year?: string; month?: string }> }) {
  const sp = await searchParams;
  const now = new Date();
  const year = Number(sp.year) || now.getUTCFullYear();
  const month = Number(sp.month) || now.getUTCMonth() + 1;
  const me = await serverApi.getMe();
  const lang = me.preferredLanguage;
  const q = await serverApi.getMyQuality(year, month);
  const m = q.month;
  const r = q.retention;
  const prev = shift(year, month, -1);
  const next = shift(year, month, 1);

  return (
    <main className="mx-auto max-w-3xl p-4 sm:p-8">
      <PageHeader title={t(lang, 'mqTitle')} role={me.role} language={lang} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
      <div className="-mt-4 mb-6 flex items-center gap-4">
        <h2 className="text-lg font-semibold text-zinc-900">{monthName(lang, month - 1)} {year}</h2>
        <MonthNav base="/me/quality" year={year} month={month} prev={prev} next={next} language={lang} />
      </div>

      <div className="grid grid-cols-2 gap-3">
        <div className="rounded-2xl bg-white p-5 ring-1 ring-zinc-200">
          <div className="text-4xl font-semibold tabular-nums text-emerald-700">{m.fixes}</div>
          <div className="mt-1 text-sm font-medium text-zinc-900">{t(lang, 'mqFixes')}</div>
          <p className="mt-1 text-xs text-zinc-500">{t(lang, 'mqFixesHint')}</p>
        </div>
        <div className="rounded-2xl bg-white p-5 ring-1 ring-zinc-200">
          <div className={`text-4xl font-semibold tabular-nums ${m.redos > 0 ? 'text-rose-700' : 'text-zinc-900'}`}>{m.redos}</div>
          <div className="mt-1 text-sm font-medium text-zinc-900">{t(lang, 'mqRedos')}</div>
          <p className="mt-1 text-xs text-zinc-500">{t(lang, 'mqRedosHint')}</p>
        </div>
      </div>
      <p className="mt-3 text-sm text-zinc-600">
        <b className="tabular-nums text-zinc-900">{m.fixesPer100.toFixed(1)}</b> {t(lang, 'mqPer100').toLowerCase()}{' '}
        <span className="text-zinc-500">({tf(lang, 'mqOf', { n: m.bookings })})</span>
      </p>

      <section className="mt-8">
        <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(lang, 'mqList')}</h2>
        {m.items.length === 0 ? (
          <p className="text-sm text-zinc-500">{t(lang, 'mqNone')}</p>
        ) : (
          <ul className="divide-y divide-zinc-100 overflow-hidden rounded-xl bg-white ring-1 ring-zinc-200">
            {m.items.map((i, idx) => (
              <li key={idx} className="flex items-center gap-3 px-4 py-3 text-sm">
                <span className={`rounded-full px-2.5 py-0.5 text-xs font-medium ${i.kind === 'REDO' ? 'bg-rose-50 text-rose-700' : 'bg-emerald-50 text-emerald-700'}`}>
                  {t(lang, i.kind === 'REDO' ? 'mqRedos' : 'mqFixes')}
                </span>
                <span className="text-zinc-500">{new Date(i.when).toLocaleDateString(lang === 'RU' ? 'ru-RU' : 'en-US', { month: 'short', day: 'numeric', timeZone: 'America/Los_Angeles' })}</span>
                <span className="flex-1 text-zinc-900">{i.client}</span>
                <span className="text-xs text-zinc-500">{i.otherMaster ? tf(lang, 'mqFixedBy', { name: i.otherMaster }) : t(lang, 'mqYours')}</span>
              </li>
            ))}
          </ul>
        )}
      </section>

      {r && (
        <section className="mt-8">
          <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(lang, 'mqRetention')}</h2>
          <div className="grid grid-cols-2 gap-3 sm:grid-cols-4">
            {[
              [t(lang, 'mqClients'), String(r.clientsSeen)],
              [t(lang, 'mqNew'), String(r.newToProvider)],
              [t(lang, 'mqReturning'), String(r.returningToProvider)],
              [t(lang, 'mqRebook'), pct(r.sameDayRebookRate)],
            ].map(([label, value]) => (
              <div key={label} className="rounded-xl bg-white p-4 ring-1 ring-zinc-200">
                <div className="text-2xl font-semibold tabular-nums text-zinc-900">{value}</div>
                <div className="mt-1 text-xs text-zinc-500">{label}</div>
              </div>
            ))}
          </div>
          {r.cohortSize > 0 && (
            <p className="mt-3 text-sm text-zinc-600">
              {tf(lang, 'mqReturnRate', { d: r.windowDays })}:{' '}
              {r.cohortMatured ? <b className="text-zinc-900">{pct(r.providerRetention)}</b> : <span className="text-zinc-500">{tf(lang, 'mqTooSoon', { d: r.windowDays })}</span>}
            </p>
          )}
        </section>
      )}
    </main>
  );
}
