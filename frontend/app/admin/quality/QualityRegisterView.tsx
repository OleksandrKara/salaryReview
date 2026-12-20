import { t } from '../../lib/i18n';
import type { Language, QualityRegister } from '../../lib/types';

const th = 'px-3 py-2 text-left text-xs font-medium uppercase tracking-wide text-zinc-500';
const td = 'px-3 py-2 align-top text-sm text-zinc-800';

export default function QualityRegisterView({ register, language = null }: { register: QualityRegister; language?: Language | null }) {
  const attention = register.fixes.filter((f) => f.needsAttention);
  const missing = register.redoNotes.filter((n) => !n.recorded);
  return (
    <div className="flex flex-col gap-8">
      <section className="rounded-lg bg-zinc-50 p-4 ring-1 ring-zinc-200">
        <h2 className="mb-2 text-sm font-semibold text-zinc-800">{t(language, 'qHowTitle')}</h2>
        <ol className="list-decimal space-y-1.5 pl-5 text-sm text-zinc-700">
          {(['qHow1', 'qHow2', 'qHow3', 'qHow4'] as const).map((k) => <li key={k}>{t(language, k)}</li>)}
        </ol>
      </section>

      <section>
        <h2 className="mb-2 text-sm font-semibold text-zinc-800">{t(language, 'qSummary')}</h2>
        <div className="overflow-x-auto rounded-lg ring-1 ring-zinc-200">
          <table className="w-full min-w-[560px]">
            <thead className="bg-zinc-50"><tr>
              <th className={th}>{t(language, 'qMaster')}</th><th className={th}>{t(language, 'qBookings')}</th><th className={th}>{t(language, 'qFixes')}</th>
              <th className={th}>{t(language, 'qPer100')}</th><th className={th}>{t(language, 'qRedos')}</th><th className={th}>{t(language, 'qCandidates')}</th>
            </tr></thead>
            <tbody className="divide-y divide-zinc-100">
              {register.summary.map((r) => (
                <tr key={r.providerId}>
                  <td className={`${td} font-medium`}>{r.name}</td><td className={`${td} tabular-nums`}>{r.bookings}</td>
                  <td className={`${td} tabular-nums`}>{r.fixesOfOwnWork}</td><td className={`${td} tabular-nums`}>{r.fixesPer100.toFixed(1)}</td>
                  <td className={`${td} tabular-nums`}>{r.redos}</td>
                  <td className={`${td} tabular-nums ${r.redoCandidates > 0 ? 'font-semibold text-amber-700' : ''}`}>{r.redoCandidates}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>

      <section>
        <h2 className="mb-2 text-sm font-semibold text-zinc-800">{t(language, 'qAttention')}</h2>
        {attention.length === 0 && missing.length === 0 ? (
          <p className="text-sm text-zinc-500">{t(language, 'qNothing')}</p>
        ) : (
          <ul className="space-y-2">
            {attention.map((f) => (
              <li key={f.bookingId} className="rounded-lg bg-amber-50 p-3 text-sm text-amber-900 ring-1 ring-amber-200">
                {f.when}, {f.fixer}, {f.client}: {f.originalMaster ? `${f.originalMaster}: ${f.how}` : t(language, 'qUnknownOriginal')}{f.note ? ` (${f.note})` : ''}
              </li>
            ))}
            {missing.map((n) => (
              <li key={n.bookingId} className="rounded-lg bg-amber-50 p-3 text-sm text-amber-900 ring-1 ring-amber-200">
                {n.when}, {n.master}, {n.client}: {n.note} ({t(language, 'qNotRecorded')})
              </li>
            ))}
          </ul>
        )}
      </section>

      <section>
        <h2 className="mb-2 text-sm font-semibold text-zinc-800">{t(language, 'qFixList')}</h2>
        <div className="overflow-x-auto rounded-lg ring-1 ring-zinc-200">
          <table className="w-full min-w-[720px]">
            <thead className="bg-zinc-50"><tr>
              <th className={th}>{t(language, 'qWhen')}</th><th className={th}>{t(language, 'qStatus')}</th><th className={th}>{t(language, 'qFixer')}</th>
              <th className={th}>{t(language, 'qOriginal')}</th><th className={th}>{t(language, 'qHowFound')}</th><th className={th}>{t(language, 'qClient')}</th><th className={th}>{t(language, 'qNote')}</th>
            </tr></thead>
            <tbody className="divide-y divide-zinc-100">
              {register.fixes.map((f) => (
                <tr key={f.bookingId} className={f.needsAttention ? 'bg-amber-50' : ''}>
                  <td className={`${td} whitespace-nowrap`}>{f.when} ({f.minutes} {t(language, 'qMin')}, {f.timeSource === 'reported' ? t(language, 'qReported') : t(language, 'qEstimate')})</td><td className={td}>{f.status}</td><td className={td}>{f.fixer}</td>
                  <td className={`${td} font-medium`}>{f.originalMaster || '?'}</td><td className={`${td} text-zinc-500`}>{f.how}</td><td className={td}>{f.client}</td><td className={`${td} text-zinc-500`}>{f.note}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>

      <section>
        <h2 className="mb-2 text-sm font-semibold text-zinc-800">{t(language, 'qRedoNotes')}</h2>
        <ul className="space-y-1 text-sm text-zinc-700">
          {register.redoNotes.map((n) => (
            <li key={n.bookingId}>{n.when}, {n.master}, {n.client}: {n.note} <span className={n.recorded ? 'text-emerald-700' : 'font-semibold text-amber-700'}>({n.recorded ? t(language, 'qRecorded') : t(language, 'qNotRecorded')})</span></li>
          ))}
        </ul>
      </section>

      <section>
        <h2 className="mb-2 text-sm font-semibold text-zinc-800">{t(language, 'qRedoList')}</h2>
        <ul className="space-y-1 text-sm text-zinc-700">
          {register.redos.map((r) => (
            <li key={r.id}>{r.redoDate}: {r.originalMaster} → {r.redoMaster}, ${r.amount.toFixed(2)}{r.service ? `, ${r.service}` : ''}</li>
          ))}
        </ul>
      </section>
    </div>
  );
}
