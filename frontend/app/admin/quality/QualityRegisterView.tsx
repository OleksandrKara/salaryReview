import { t } from '../../lib/i18n';
import type { Language, QualityRegister } from '../../lib/types';

type Entry = {
  key: string;
  at: string;
  when: string;
  redo: boolean;
  fixer: string;
  original: string;
  client: string;
  minutes: string;
  status: string;
  notOnRedosPage: boolean;
};

export default function QualityRegisterView({ register, language = null }: { register: QualityRegister; language?: Language | null }) {
  const entries: Entry[] = [
    ...register.fixes.map((f) => ({
      key: f.bookingId, at: f.at, when: f.when, redo: false, fixer: f.fixer, original: f.originalMaster, client: f.client,
      minutes: `${f.minutes} ${t(language, 'qMin')}, ${f.timeSource === 'reported' ? t(language, 'qReported') : t(language, 'qEstimate')}`,
      status: f.status, notOnRedosPage: false,
    })),
    ...register.redoNotes.map((n) => ({
      key: n.bookingId, at: n.at, when: n.when, redo: true, fixer: n.master, original: n.originalMaster, client: n.client,
      minutes: n.note.replace(/ min, reported$/, ` ${t(language, 'qMin')}, ${t(language, 'qReported')}`).replace(/ min, estimate$/, ` ${t(language, 'qMin')}, ${t(language, 'qEstimate')}`),
      status: 'ACCEPTED', notOnRedosPage: !n.recorded && n.originalMaster !== n.master,
    })),
  ].sort((a, b) => b.at.localeCompare(a.at));

  return (
    <div className="flex flex-col gap-8">
      <section>
        <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(language, 'qSummary')}</h2>
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
          {register.summary.map((r) => {
            const redos = r.redos + r.redoCandidates;
            return (
              <div key={r.providerId} className="rounded-xl bg-white p-4 ring-1 ring-zinc-200">
                <div className="text-sm font-medium text-zinc-900">{r.name}</div>
                <div className="mt-2 flex items-baseline gap-2">
                  <span className="text-3xl font-semibold tabular-nums text-zinc-900">{r.fixesPer100.toFixed(1)}</span>
                  <span className="text-xs text-zinc-500">{t(language, 'qPer100')}</span>
                </div>
                <div className="mt-3 flex gap-4 text-xs text-zinc-600">
                  <span><b className="tabular-nums text-zinc-900">{r.bookings}</b> {t(language, 'qBookings')}</span>
                  <span><b className="tabular-nums text-zinc-900">{r.fixesOfOwnWork}</b> {t(language, 'qFixes')}</span>
                  <span><b className={`tabular-nums ${redos > 0 ? 'text-rose-700' : 'text-zinc-900'}`}>{redos}</b> {t(language, 'qRedos')}</span>
                </div>
              </div>
            );
          })}
        </div>
      </section>

      <section>
        <h2 className="mb-3 text-sm font-semibold text-zinc-800">{t(language, 'qList')}</h2>
        {entries.length === 0 ? (
          <p className="text-sm text-zinc-500">{t(language, 'qNothing')}</p>
        ) : (
          <ul className="divide-y divide-zinc-100 overflow-hidden rounded-xl bg-white ring-1 ring-zinc-200">
            {entries.map((e) => (
              <li key={e.key} className="flex flex-col gap-1 px-4 py-3 sm:flex-row sm:items-center sm:gap-4">
                <span className={`w-fit rounded-full px-2.5 py-0.5 text-xs font-medium ${e.redo ? 'bg-rose-50 text-rose-700' : 'bg-emerald-50 text-emerald-700'}`}>
                  {t(language, e.redo ? 'qKindRedo' : 'qKindFix')}
                </span>
                <span className="text-sm text-zinc-500 sm:w-40">{e.when}</span>
                <span className="flex-1 text-sm text-zinc-900">
                  {e.original ? <b className="font-medium">{e.original}</b> : <span className="text-amber-700">{t(language, 'qUnknownOriginal')}</span>}
                  {e.original && e.original !== e.fixer ? <span className="text-zinc-500"> → {e.fixer}</span> : null}
                  <span className="text-zinc-500">, {e.client}</span>
                </span>
                <span className="text-xs text-zinc-500">
                  {e.minutes}
                  {e.status !== 'ACCEPTED' ? ` · ${e.status.toLowerCase()}` : ''}
                </span>
              </li>
            ))}
          </ul>
        )}
      </section>

      {register.redos.length > 0 && (
        <details className="rounded-xl bg-zinc-50 p-4 ring-1 ring-zinc-200">
          <summary className="cursor-pointer text-sm font-medium text-zinc-800">{t(language, 'qRedoList')}</summary>
          <ul className="mt-3 space-y-1 text-sm text-zinc-700">
            {register.redos.map((r) => (
              <li key={r.id}>{r.redoDate}: {r.originalMaster} → {r.redoMaster}, ${r.amount.toFixed(2)}{r.service ? `, ${r.service}` : ''}</li>
            ))}
          </ul>
        </details>
      )}

      <section className="rounded-xl bg-zinc-50 p-4 ring-1 ring-zinc-200">
        <h2 className="mb-2 text-sm font-semibold text-zinc-800">{t(language, 'qHowTitle')}</h2>
        <ol className="list-decimal space-y-1.5 pl-5 text-sm text-zinc-700">
          {(['qHow1', 'qHow2', 'qHow3'] as const).map((k) => <li key={k}>{t(language, k)}</li>)}
        </ol>
      </section>
    </div>
  );
}
