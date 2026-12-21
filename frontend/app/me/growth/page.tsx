import { serverApi } from '../../lib/serverApi';
import PageHeader from '../../components/PageHeader';
import GrowthChecklist from '../../components/GrowthChecklist';
import LevelLadder from '../../components/LevelLadder';
import { t, tf } from '../../lib/i18n';

const usd = (n: number) => n.toLocaleString('en-US', { style: 'currency', currency: 'USD', maximumFractionDigits: 0 });

// A W2 master's own growth: her level, what the next level asks, what to work on, and what each level could mean for pay.
export default async function MyGrowthPage() {
  const me = await serverApi.getMe();
  const lang = me.preferredLanguage;
  const g = await serverApi.getMyGrowth().catch(() => null);

  if (!g) {
    return (
      <main className="mx-auto max-w-3xl p-4 sm:p-8">
        <PageHeader title={t(lang, 'grTitle')} role={me.role} language={lang} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
        <p className="text-sm text-zinc-600">{t(lang, 'grNotW2')}</p>
      </main>
    );
  }

  const cur = g.level != null ? g.levels[g.level - 1] : null;
  const next = g.level != null && g.level < 5 ? g.levels[g.level] : null;
  const focus = g.level == null ? (g.qualifiesFor != null && g.qualifiesFor < 5 ? g.levels[g.qualifiesFor] : null) : next;
  const banner =
    g.status === 'UP' ? { cls: 'bg-emerald-50 text-emerald-900 ring-emerald-200', text: tf(lang, 'grUp', { n: g.level! + 1 }) }
    : g.status === 'DOWN' ? { cls: 'bg-amber-50 text-amber-900 ring-amber-200', text: t(lang, 'grDown') }
    : g.status === 'OK' ? { cls: 'bg-zinc-50 text-zinc-800 ring-zinc-200', text: t(lang, 'grOk') }
    : g.status === 'NO_DATA' ? { cls: 'bg-zinc-50 text-zinc-700 ring-zinc-200', text: t(lang, 'grNoData') }
    : { cls: 'bg-zinc-50 text-zinc-700 ring-zinc-200', text: g.qualifiesFor != null ? tf(lang, 'grMatches', { n: g.qualifiesFor }) : t(lang, 'grNoLevel') };
  const currentFail = cur ? cur.requirements.filter((r) => r.met === false) : [];
  const nextFail = focus ? focus.requirements.filter((r) => r.met !== true) : [];
  const workOn = [...currentFail, ...nextFail.filter((r) => !currentFail.some((c) => c.key === r.key))];

  return (
    <main className="mx-auto max-w-3xl p-4 sm:p-8">
      <PageHeader title={t(lang, 'grTitle')} role={me.role} language={lang} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />

      <section className="rounded-2xl bg-white p-5 ring-1 ring-zinc-200">
        {cur ? (
          <div className="flex flex-wrap items-baseline gap-x-4 gap-y-1">
            <span className="text-4xl font-semibold text-zinc-900">{tf(lang, 'grLevel', { n: cur.n })}</span>
            <span className="text-sm text-zinc-600">{tf(lang, 'grRate', { rate: cur.rate.toFixed(2) })}</span>
          </div>
        ) : (
          <p className="text-lg font-medium text-zinc-900">{t(lang, 'grNoLevel')}</p>
        )}
        <p className={`mt-3 rounded-lg px-3 py-2 text-sm ring-1 ${banner.cls}`}>{banner.text}</p>
        <p className="mt-2 text-xs text-zinc-600">{tf(lang, 'grPeriod', { d: g.metrics.windowDays })}</p>
      </section>

      {focus ? (
        <section className="mt-8">
          <h2 className="mb-3 text-sm font-semibold text-zinc-800">{tf(lang, 'grNextTitle', { n: focus.n })}</h2>
          <GrowthChecklist level={focus} metrics={g.metrics} language={lang} />
        </section>
      ) : cur && g.level === 5 ? (
        <p className="mt-6 text-sm text-zinc-700">{t(lang, 'grMaxLevel')}</p>
      ) : null}

      {cur && g.status !== 'UP' && (
        <section className="mt-8">
          <h2 className="mb-3 text-sm font-semibold text-zinc-800">{tf(lang, 'grYourTitle', { n: cur.n })}</h2>
          <GrowthChecklist level={cur} metrics={g.metrics} language={lang} />
        </section>
      )}

      {workOn.length > 0 && (
        <section className="mt-8">
          <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(lang, 'grWorkOn')}</h2>
          <ul className="flex flex-col gap-2 text-sm text-zinc-700">
            {workOn.map((r) => (
              <li key={r.key} className="rounded-xl bg-white p-3 ring-1 ring-zinc-200">
                <b className="text-zinc-900">{t(lang, `grReq_${r.key}` as Parameters<typeof t>[1])}.</b> {t(lang, `grTip_${r.key}` as Parameters<typeof t>[1])}
              </li>
            ))}
          </ul>
        </section>
      )}

      <section className="mt-8">
        <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(lang, 'grLadderTitle')}</h2>
        <LevelLadder levels={g.levels} current={g.level} language={lang} />
      </section>

      <section className="mt-8">
        <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(lang, 'grMoneyTitle')}</h2>
        <ul className="divide-y divide-zinc-100 overflow-hidden rounded-xl bg-white ring-1 ring-zinc-200">
          {g.levels.map((l) => {
            const here = g.level === l.n;
            const ok = g.qualifiesFor != null && l.n === g.qualifiesFor && !here;
            return (
              <li key={l.n} className={`flex flex-wrap items-center justify-between gap-x-4 gap-y-1 px-4 py-3 ${here ? 'bg-zinc-50' : ''}`}>
                <div>
                  <div className="text-sm font-medium text-zinc-900">
                    {tf(lang, 'grLevel', { n: l.n })} · {tf(lang, 'grRate', { rate: l.rate.toFixed(2) })}
                    {here && <span className="ml-2 rounded-full bg-zinc-900 px-2 py-0.5 text-xs font-medium text-white">{t(lang, 'grYouAreHere')}</span>}
                    {ok && <span className="ml-2 rounded-full bg-emerald-100 px-2 py-0.5 text-xs font-medium text-emerald-800">{t(lang, 'grQualify')}</span>}
                  </div>
                  {l.bonusOver != null && l.bonusPer != null && <div className="text-xs text-zinc-500">{tf(lang, 'grBonus', { per: l.bonusPer, over: l.bonusOver })}</div>}
                </div>
                <div className="text-right tabular-nums">
                  <div className="text-lg font-semibold text-zinc-900">{usd(l.monthlyEstimate)}</div>
                  <div className="text-xs text-zinc-500">{t(lang, 'grPerMonth')}</div>
                </div>
              </li>
            );
          })}
        </ul>
        <p className="mt-2 text-xs text-zinc-500">{t(lang, 'grMoneyNote')}</p>
      </section>
    </main>
  );
}
