'use client';

import TimeField from '../components/TimeField';
import type { Language } from '../lib/types';
import { t } from '../lib/i18n';
import { type Row, type RowProblem, byStart, clock, shift } from './blocks';

const focus = 'focus:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900';
const btn = `min-h-[44px] min-w-[44px] rounded-md border border-zinc-300 bg-white px-2 text-sm text-zinc-800 disabled:opacity-40 ${focus}`;
const field = `block min-h-[44px] w-full min-w-0 max-w-full appearance-none rounded-md border border-zinc-300 bg-white px-2 py-2 text-center text-base tabular-nums ${focus}`;

function TimeRow({ lang, label, value, onChange, isEnd }: { lang: Language; label: string; value: string; onChange: (v: string) => void; isEnd?: boolean }) {
  return (
    <div className="grid grid-cols-[44px_minmax(0,1fr)_44px] items-center gap-x-1.5 gap-y-0.5 min-[480px]:grid-cols-[3.5rem_44px_minmax(0,1fr)_44px]">
      <span className="col-span-3 text-xs text-zinc-600 min-[480px]:col-span-1">{label}</span>
      <button type="button" className={btn} disabled={!value} aria-label={`${label} ${t(lang, 'tbMinus5')}`} onClick={() => onChange(shift(value, -5, isEnd))}>-5</button>
      <TimeField label={label} value={value} onChange={onChange} className="scroll-mb-40 scroll-mt-24" />
      <button type="button" className={btn} disabled={!value} aria-label={`${label} ${t(lang, 'tbPlus5')}`} onClick={() => onChange(shift(value, 5, isEnd))}>+5</button>
    </div>
  );
}

export default function BlockList({ lang, rows, removed, errors, nowAt, onChange }: {
  lang: Language; rows: Row[]; removed: Row[]; errors: Map<string, RowProblem>; nowAt: number | null;
  onChange: (rows: Row[], removed: Row[]) => void;
}) {
  const set = (key: string, patch: Partial<Row>) => onChange(rows.map((r) => (r.key === key ? { ...r, ...patch } : r)), removed);
  const drop = (r: Row) => onChange(rows.filter((x) => x.key !== r.key), r.scheduledS ? [...removed, r] : removed);
  const restore = (r: Row) => onChange(byStart([...rows, { ...r, s: r.scheduledS, e: r.scheduledE }]), removed.filter((x) => x.key !== r.key));
  const add = () => onChange([...rows, { key: `custom-${Date.now()}`, s: '', e: '', kind: 'CUSTOM', label: '', client: '', scheduledS: '', scheduledE: '' }], removed);
  return (
    <div className="flex min-w-0 flex-col gap-2">
      {rows.map((r) => {
        const err = errors.get(r.key);
        const changed = r.scheduledS && (r.s !== r.scheduledS || r.e !== r.scheduledE);
        const title = r.label || t(lang, r.kind === 'CUSTOM' ? 'tbCustom' : r.kind === 'RECORDED' ? 'tbRecorded' : 'tbAppointment');
        return (
          <div key={r.key} role="group" aria-label={title} className={`flex min-w-0 flex-col gap-2 rounded-lg border p-2.5 ${err ? 'border-red-400' : 'border-zinc-200'}`}>
            <div className="min-w-0">
              {r.kind === 'CUSTOM' ? (
                <input maxLength={80} aria-label={t(lang, 'tbCustomName')} placeholder={t(lang, 'tbCustomName')} value={r.label}
                  onChange={(e) => set(r.key, { label: e.target.value })}
                  className={`block min-h-[44px] w-full min-w-0 rounded-md border border-zinc-300 bg-white px-2 text-base ${focus}`} />
              ) : (
                <div className="break-words text-sm font-medium">{title}</div>
              )}
              <div className="break-words text-xs text-zinc-500">
                {r.client}
                {r.kind === 'NO_SHOW' && ` · ${t(lang, 'tbNoShow')}`}
                {r.scheduledS && <span className="tabular-nums">{r.client ? ' · ' : ''}{t(lang, 'tbScheduled')} {r.scheduledS}-{r.scheduledE}</span>}
              </div>
            </div>
            <TimeRow lang={lang} label={t(lang, 'tbStart')} value={r.s} onChange={(v) => set(r.key, { s: v })} />
            <TimeRow lang={lang} label={t(lang, 'tbEnd')} value={r.e} isEnd onChange={(v) => set(r.key, { e: v })} />
            {err && <div role="alert" className="text-xs text-red-700">{t(lang, err)}</div>}
            <div className="flex flex-wrap items-center gap-1.5">
              <span className="text-xs text-zinc-600">{t(lang, 'tbEarly')}</span>
              {[15, 30, 60].map((m) => (
                <button key={m} type="button" className={btn} disabled={!r.e} onClick={() => set(r.key, { e: shift(r.e, -m, true) })}>-{m}</button>
              ))}
              {nowAt != null && r.s && (
                <button type="button" className={btn} onClick={() => set(r.key, { e: clock(Math.floor(nowAt / 5) * 5) })}>{t(lang, 'tbNow')}</button>
              )}
              {changed && (
                <button type="button" className={btn} onClick={() => set(r.key, { s: r.scheduledS, e: r.scheduledE })}>{t(lang, 'tbAsScheduled')}</button>
              )}
              <button type="button" className={`${btn} ml-auto !border-red-300 !text-red-700`} onClick={() => drop(r)}>{t(lang, r.kind === 'CUSTOM' ? 'tbRemove' : 'tbNotWorked')}</button>
            </div>
          </div>
        );
      })}
      {removed.map((r) => (
        <div key={r.key} className="flex min-w-0 items-center justify-between gap-2 rounded-lg border border-dashed border-zinc-300 px-2.5 py-1.5 text-xs text-zinc-500">
          <span className="min-w-0 break-words">{t(lang, 'tbRemoved')}: {r.scheduledS} {r.label} {r.client}</span>
          <button type="button" className={btn} onClick={() => restore(r)}>{t(lang, 'tbRestore')}</button>
        </div>
      ))}
      <button type="button" className={`${btn} w-full border-dashed`} onClick={add}>{t(lang, 'tbAdd')}</button>
    </div>
  );
}
