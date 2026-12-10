'use client';

import { useState } from 'react';
import type { Language } from '../lib/types';
import { t } from '../lib/i18n';
import { type BlockInput, type DayView, hhmm, laToIso } from '../lib/timecards';
import BlockList from './BlockList';
import DayTimeline from './DayTimeline';
import { type Row, byStart, problems, toInput, toRow } from './blocks';

type BreakEdit = { start: string; end: string; kind: string };

/** The approver's correction, in the same block format the worker uses. Pauses between blocks are the unpaid breaks. */
export default function AdjustPanel({ lang, day, busy, err, onConfirm, onClose }: {
  lang: Language; day: DayView; busy: boolean; err: string;
  onConfirm: (blocks: BlockInput[], note: string, rests: BreakEdit[]) => void; onClose: () => void;
}) {
  const [rows, setRows] = useState<Row[]>(() => day.blocks.map(toRow));
  const [removed, setRemoved] = useState<Row[]>(() => (day.removedBlocks ?? []).map(toRow));
  const [rests, setRests] = useState(() => day.timecards.flatMap((c) => c.breaks).filter((b) => b.kind === 'PAID_REST').map((b) => ({ s: hhmm(b.start), e: hhmm(b.end) })));
  const [note, setNote] = useState('');
  const errors = problems(rows, null);
  const restsOk = rests.every((r) => r.s && r.e && r.e > r.s);
  const setRest = (i: number, k: 's' | 'e', v: string) => setRests(rests.map((r, j) => (j === i ? { ...r, [k]: v } : r)));
  const focus = 'focus:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900 focus-visible:ring-offset-1';
  const inputCls = `min-h-[44px] block w-full min-w-0 max-w-full appearance-none rounded-md border border-zinc-300 bg-white px-2 py-2 text-base sm:text-sm ${focus}`;
  const btnCls = `min-h-[44px] rounded-md border border-zinc-300 bg-white px-3 py-2 text-sm ${focus}`;
  return (
    <div role="dialog" aria-label={t(lang, 'tcAdjustTitle')} className="mt-3 flex min-w-0 flex-col gap-3 rounded-lg border border-zinc-300 bg-zinc-50 p-2.5 text-sm sm:p-3">
      <div className="font-medium">{t(lang, 'tcAdjustTitle')}</div>
      <p className="text-xs text-zinc-600">{t(lang, day.source === 'SQUARE' ? 'tcAdjustHintSquare' : 'tcAdjustHintDraft')} {t(lang, 'tbAdjustPauses')}</p>
      <DayTimeline lang={lang} rows={rows} />
      <BlockList lang={lang} rows={rows} removed={removed} errors={errors} nowAt={null} onChange={(r, g) => { setRows(r); setRemoved(g); }} />
      <div className="flex flex-col gap-2">
        <div className="text-xs text-zinc-700">{t(lang, 'tbRests')}</div>
        {rests.map((r, i) => (
          <div key={i} className="grid grid-cols-[minmax(0,1fr)_minmax(0,1fr)] items-center gap-2 sm:grid-cols-[minmax(0,1fr)_minmax(0,1fr)_auto]">
            <input type="time" aria-label={t(lang, 'tcAdjustBreakFrom')} value={r.s} onChange={(e) => setRest(i, 's', e.target.value)} className={inputCls} />
            <input type="time" aria-label={t(lang, 'tcAdjustBreakTo')} value={r.e} onChange={(e) => setRest(i, 'e', e.target.value)} className={inputCls} />
            <button type="button" onClick={() => setRests(rests.filter((_, j) => j !== i))} className={`${btnCls} col-span-2 sm:col-span-1`}>{t(lang, 'tcAdjustBreakRemove')}</button>
          </div>
        ))}
        <button type="button" onClick={() => setRests([...rests, { s: '', e: '' }])} className={`${btnCls} w-full self-start sm:w-auto`}>{t(lang, 'tbAddRest')}</button>
      </div>
      <label className="flex flex-col gap-1 text-xs text-zinc-700">
        {t(lang, 'tcAdjustReason')}
        <input maxLength={300} value={note} onChange={(ev) => setNote(ev.target.value)} placeholder={t(lang, 'tcAdjustReasonPh')} className={inputCls} />
      </label>
      <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
        <button
          type="button"
          disabled={busy || rows.length === 0 || errors.size > 0 || !restsOk || !note.trim()}
          onClick={() => onConfirm(byStart(rows).map((r) => toInput(day.date, r)), note.trim(), rests.map((r) => ({ start: laToIso(day.date, r.s), end: laToIso(day.date, r.e), kind: 'REST' })))}
          className={`min-h-[44px] w-full rounded-md bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-50 sm:w-auto ${focus}`}
        >
          {t(lang, 'tcAdjustSave')}
        </button>
        <button type="button" onClick={onClose} className={`${btnCls} w-full px-4 sm:w-auto`}>{t(lang, 'tcKeep')}</button>
      </div>
      {err && <div role="alert" className="text-sm text-red-700">{err}</div>}
    </div>
  );
}
