import { fmtMinutes } from '../lib/workTimeFormat';
import { t } from '../lib/i18n';
import type { Language, WorkTimeKind } from '../lib/types';

// Real average time per kind of service for one period, with the time written in the calendar next to it.
export default function KindTable({ kinds, language = null }: { kinds: WorkTimeKind[]; language?: Language | null }) {
  const h = t(language, 'wtHours');
  const m = t(language, 'wtMin');
  return (
    <div className="overflow-x-auto">
      <table className="w-full min-w-[440px] text-sm tabular-nums">
        <thead className="text-xs uppercase tracking-wide text-zinc-500">
          <tr>
            <th className="px-2 py-1.5 text-left font-medium">{t(language, 'wtKindCol')}</th>
            <th className="px-2 py-1.5 text-right font-medium">{t(language, 'wtAvgCol')}</th>
            <th className="px-2 py-1.5 text-right font-medium">{t(language, 'wtCleanCol')}</th>
            <th className="px-2 py-1.5 text-right font-medium">{t(language, 'wtBookedCol')}</th>
            <th className="px-2 py-1.5 text-right font-medium">{t(language, 'wtCountCol')}</th>
          </tr>
        </thead>
        <tbody className="divide-y divide-zinc-100">
          {kinds.map((k) => (
            <tr key={k.kind}>
              <td className="px-2 py-1.5 text-zinc-800">{t(language, `wtKind_${k.kind}` as Parameters<typeof t>[1])}</td>
              <td className="px-2 py-1.5 text-right font-medium text-zinc-900">{fmtMinutes(k.avgMin, h, m)}</td>
              <td className="px-2 py-1.5 text-right text-zinc-600">{k.cleanAvgMin == null ? '-' : fmtMinutes(k.cleanAvgMin, h, m)}</td>
              <td className="px-2 py-1.5 text-right text-zinc-500">{fmtMinutes(k.avgBookedMin, h, m)}</td>
              <td className="px-2 py-1.5 text-right text-zinc-500">{k.n}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
