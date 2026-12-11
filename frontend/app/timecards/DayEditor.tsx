'use client';

import { useEffect, useRef, useState } from 'react';
import type { Language } from '../lib/types';
import { t, tf } from '../lib/i18n';
import { type BlockInput, type DayView, hhmm, setTcLanguage } from '../lib/timecards';
import BlockList from './BlockList';
import BreakQuestions, { type QState, complete, initStates, toPayload } from './BreakQuestions';
import DayTimeline from './DayTimeline';
import ObviousNote from './ObviousNote';
import { type Row, byStart, nowMins, problems, toInput, toRow } from './blocks';

export type DaySubmit = { blocks: BlockInput[]; removed: string[]; note: string | null; mealWaiver: boolean; answers?: ReturnType<typeof toPayload> };

type Step = 'times' | 'breaks' | 'done';
type SaveState = 'idle' | 'saving' | 'saved' | 'error';

const focus = 'focus:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900 focus-visible:ring-offset-2';
const primary = `min-h-[48px] w-full rounded-md bg-zinc-900 px-4 py-3 text-sm font-medium text-white disabled:opacity-50 ${focus}`;
const secondary = `min-h-[44px] w-full rounded-md border border-zinc-300 bg-white px-4 py-2.5 text-sm text-zinc-800 ${focus}`;

/** A worker's day in two steps: first the times of every block, then only the break questions the times leave open. */
export default function DayEditor({ lang, day, isToday, waiverSigned, save, submit, onChanged }: {
  lang: Language; day: DayView; isToday: boolean; waiverSigned: boolean;
  save: (blocks: BlockInput[], removed: string[]) => Promise<DayView>;
  submit: (body: DaySubmit) => Promise<DayView>;
  onChanged?: () => void;
}) {
  setTcLanguage(lang);
  const [view, setView] = useState(day);
  const [rows, setRows] = useState<Row[]>(() => day.blocks.map(toRow));
  const [removed, setRemoved] = useState<Row[]>(() => (day.removedBlocks ?? []).map(toRow));
  const [step, setStep] = useState<Step>(day.status === 'WORKER_CONFIRMED' ? 'done' : 'times');
  const [qs, setQs] = useState<QState[]>([]);
  const [note, setNote] = useState(day.note ?? '');
  const [waiver, setWaiver] = useState(day.mealWaiver);
  const [saving, setSaving] = useState<SaveState>('idle');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState('');
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const chain = useRef<Promise<unknown>>(Promise.resolve());
  const top = useRef<HTMLDivElement>(null);

  // The editor only mounts in the browser, after the day has loaded, so the clock can be read on first render.
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!isToday) return;
    const id = setInterval(() => setNow(Date.now()), 60_000);
    return () => clearInterval(id);
  }, [isToday]);
  const nowAt = isToday ? nowMins(now) : null;

  const errors = problems(rows, nowAt == null ? null : nowAt + 15);
  const valid = errors.size === 0;
  const needsNote = rows.length === 0 || view.source === 'NONE' || view.source === 'VOIDED';

  const payload = (r: Row[], gone: Row[]) => ({ blocks: byStart(r).map((x) => toInput(day.date, x)), removed: gone.map((x) => x.key) });

  function edit(next: Row[], gone: Row[]) {
    setRows(next);
    setRemoved(gone);
    setErr('');
    setSaving('idle');
    if (timer.current) clearTimeout(timer.current);
    if (problems(next, nowAt == null ? null : nowAt + 15).size > 0) return;
    timer.current = setTimeout(() => {
      const body = payload(next, gone);
      setSaving('saving');
      chain.current = chain.current
        .then(() => save(body.blocks, body.removed))
        .then((v) => {
          setView(v);
          setSaving('saved');
          onChanged?.();
        })
        .catch((e: Error) => {
          setSaving('error');
          setErr(e.message);
        });
    }, 900);
  }
  useEffect(() => () => { if (timer.current) clearTimeout(timer.current); }, []);

  const waived = waiver && view.paidMinutes <= 360;
  const shownIdx = (view.breakQuestions ?? []).map((_, i) => i).filter((i) => !(waived && view.breakQuestions[i].kind === 'MEAL'));
  const questions = shownIdx.map((i) => view.breakQuestions[i]);
  const states = shownIdx.map((i) => qs[i]).filter(Boolean);

  const goTop = () => requestAnimationFrame(() => top.current?.scrollIntoView({ block: 'nearest' }));

  async function send(answers: boolean) {
    if (timer.current) clearTimeout(timer.current);
    setBusy(true);
    setErr('');
    try {
      await chain.current;
      const v = await submit({
        ...payload(rows, removed),
        note: note.trim() || null,
        mealWaiver: waiver,
        ...(answers ? { answers: toPayload(day.date, states) } : {}),
      });
      setView(v);
      setSaving('saved');
      if (v.status === 'WORKER_CONFIRMED') setStep('done');
      else {
        setQs(initStates(v.breakQuestions ?? [], v.workerAnswers ?? []));
        setStep('breaks');
      }
      onChanged?.();
      goTop();
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  const upcoming = isToday
    ? view.appointments.filter((a) => a.status !== 'CANCELLED' && Date.parse(a.start) > now)
    : [];

  return (
    <div ref={top} className="flex min-w-0 scroll-mt-4 flex-col gap-3">
      <DayTimeline lang={lang} rows={rows} />
      {step === 'times' && (
        <>
          <p className="text-xs text-zinc-600">{t(lang, 'tbHint')}</p>
          <BlockList lang={lang} rows={rows} removed={removed} errors={errors} nowAt={nowAt} onChange={edit} />
          {upcoming.length > 0 && (
            <p className="rounded-md bg-sky-50 px-2.5 py-2 text-xs text-sky-900">{tf(lang, 'tbUpcoming', { times: upcoming.map((a) => hhmm(a.start)).join(', ') })}</p>
          )}
          <label className="flex flex-col gap-1 text-xs text-zinc-700">
            {t(lang, needsNote ? 'tbNoteRequired' : 'tcNote')}
            <input maxLength={300} value={note} onChange={(e) => setNote(e.target.value)} className={`min-h-[44px] w-full min-w-0 scroll-mb-40 rounded-md border border-zinc-300 bg-white px-3 text-base ${focus}`} />
          </label>
          <div aria-live="polite" className={`text-xs ${saving === 'error' ? 'text-red-700' : 'text-zinc-500'}`}>
            {!valid ? t(lang, 'tbFix') : saving === 'saving' ? t(lang, 'tbSaving') : saving === 'saved' ? t(lang, 'tbSaved') : saving === 'error' ? t(lang, 'tbSaveFailed') : ''}
          </div>
          {err && <div role="alert" className="text-sm text-red-700">{err}</div>}
          <button type="button" className={primary} disabled={busy || !valid || upcoming.length > 0 || (needsNote && !note.trim())} onClick={() => send(false)}>
            {busy ? t(lang, 'tbSaving') : t(lang, 'tbConfirmTimes')}
          </button>
        </>
      )}
      {step === 'breaks' && (
        <>
          {questions.length > 0 && <BreakQuestions lang={lang} questions={questions} states={states} onChange={(ns) => setQs(qs.map((q, i) => { const k = shownIdx.indexOf(i); return k >= 0 ? ns[k] : q; }))} />}
          {waiverSigned && view.paidMinutes <= 360 && (
            <label className="flex min-h-[44px] items-center gap-3 text-sm"><input className="h-5 w-5 shrink-0" type="checkbox" checked={waiver} onChange={(e) => setWaiver(e.target.checked)} />{t(lang, 'tcUseWaiver')}</label>
          )}
          {err && <div role="alert" className="text-sm text-red-700">{err}</div>}
          <button type="button" className={primary} disabled={busy || !complete(states)} onClick={() => send(true)}>{busy ? t(lang, 'tbSaving') : t(lang, 'tbSend')}</button>
          <button type="button" className={secondary} onClick={() => { setStep('times'); goTop(); }}>{t(lang, 'tbBack')}</button>
        </>
      )}
      {step === 'done' && (
        <>
          <p role="status" className="rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-900">{t(lang, 'tbDone')}</p>
          <ul className="flex flex-col gap-1 text-sm">
            {rows.map((r) => (
              <li key={r.key} className="flex min-w-0 gap-2"><span className="shrink-0 tabular-nums">{r.s}-{r.e}</span><span className="min-w-0 break-words text-zinc-500">{[r.label, r.client].filter(Boolean).join(' · ')}</span></li>
            ))}
          </ul>
          <ObviousNote lang={lang} day={view} />
          <button type="button" className={secondary} onClick={() => setStep('times')}>{t(lang, 'tbChange')}</button>
        </>
      )}
    </div>
  );
}
