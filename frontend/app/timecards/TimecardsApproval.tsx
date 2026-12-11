'use client';

import { useCallback, useEffect, useMemo, useState } from 'react';
import type { Language } from '../lib/types';
import { t, tf } from '../lib/i18n';
import VoidPanel from './VoidPanel';
import AdjustPanel from './AdjustPanel';
import ObviousNote from './ObviousNote';
import { reasonLabel } from './BreakQuestions';
import { type DayView, type Pattern, findingText, hhmm, hrs, tcFetch, usd, setTcLanguage } from '../lib/timecards';

const SEV = {
  INFO: 'bg-zinc-100 text-zinc-700',
  WARNING: 'bg-amber-100 text-amber-900',
  ALERT: 'bg-red-100 text-red-800',
} as const;

function DayCard({ d, owner, lang, onChange, onFixed, fixed }: { d: DayView; owner: boolean; lang: Language; onChange: () => void; onFixed?: (d: DayView) => void; fixed?: boolean }) {
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState('');
  const [voiding, setVoiding] = useState(false);
  const [adjusting, setAdjusting] = useState(false);
  const post = async (path: string, body: object) => {
    setBusy(true);
    setErr('');
    try {
      await tcFetch<DayView>(path, 'POST', body);
      onChange();
      return true;
    } catch (e) {
      setErr((e as Error).message);
      return false;
    } finally {
      setBusy(false);
    }
  };
  const base = { date: d.date, providerId: d.providerId };
  const workerDone = d.source === 'SQUARE' || d.status === 'WORKER_CONFIRMED' || d.status === 'CONFIRMED_PENDING_WRITE';
  const card = d.timecards[0];
  if (d.source === 'VOIDED') {
    return (
      <li className="flex flex-col gap-2 rounded-lg border border-dashed border-zinc-300 bg-zinc-50 p-4 sm:flex-row sm:items-center sm:justify-between">
        <div className="min-w-0 text-sm text-zinc-500">
          <div className="font-medium text-zinc-600">
            {d.providerName} <span className="font-normal">{d.date}</span>
            <span className="ml-2 rounded bg-zinc-200 px-2 py-0.5 text-xs font-normal text-zinc-700">{t(lang, 'tcStatusVOIDED')}</span>
          </div>
          {d.voidReason && <div className="mt-1 break-words text-xs">{t(lang, 'tcVoidedReason')}: {d.voidReason}</div>}
          {err && <div className="mt-1 text-xs text-red-700">{err}</div>}
        </div>
        <button disabled={busy} onClick={() => post('restore', base)} className="w-full rounded-md border border-zinc-400 bg-white px-4 py-2 text-sm disabled:opacity-50 sm:w-auto">
          {t(lang, 'tcRestore')}
        </button>
      </li>
    );
  }
  return (
    <li className="rounded-lg border border-zinc-200 bg-white p-4">
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <div className="font-medium">
          {d.providerName} <span className="text-zinc-500">{d.date}</span>
        </div>
        <span className="rounded bg-zinc-100 px-2 py-0.5 text-xs">
          {t(lang, `tcStatus${d.status}` as 'tcStatusAPPROVED')}
          {d.changedInSquare ? ' (changed in Square)' : ''}
        </span>
      </div>
      <div className="mt-1 text-sm text-zinc-600">
        {t(lang, d.source === 'SQUARE' ? 'tcSourceSQUARE' : 'tcSourceDRAFT')}
        {card ? ` · ${hhmm(card.start)}-${hhmm(card.end)}` : ''}
        {d.source === 'DRAFT' && d.appointments.length === 0 && (
          <span className="ml-2 rounded bg-amber-100 px-2 py-0.5 text-xs text-amber-800">{t(lang, 'tcManualBadge')}</span>
        )}
        {card?.breaks.length ? ` · ${card.breaks.map((b) => `${b.kind === 'UNPAID' ? 'meal' : 'rest'} ${hhmm(b.start)}-${hhmm(b.end)}`).join(', ')}` : ''}
      </div>
      {d.blocks?.length > 0 && (
        <ul className="mt-1 flex flex-col gap-0.5 text-xs text-zinc-600">
          {d.blocks.map((b) => (
            <li key={b.key} className="flex min-w-0 gap-2">
              <span className="shrink-0 tabular-nums">{hhmm(b.start)}-{hhmm(b.end)}</span>
              <span className="min-w-0 break-words">
                {[b.label ?? (b.kind === 'CUSTOM' ? t(lang, 'tbCustom') : null), b.client, b.kind === 'NO_SHOW' ? t(lang, 'tbNoShow') : null].filter(Boolean).join(' · ')}
                {b.scheduledStart && b.scheduledEnd && (b.scheduledStart !== b.start || b.scheduledEnd !== b.end) && (
                  <span className="text-amber-800"> ({t(lang, 'tbScheduled')} {hhmm(b.scheduledStart)}-{hhmm(b.scheduledEnd)})</span>
                )}
              </span>
            </li>
          ))}
        </ul>
      )}
      {(d.removedBlocks?.length ?? 0) > 0 && (
        <div className="mt-1 text-xs text-amber-800">{t(lang, 'tbRemoved')}: {d.removedBlocks.map((b) => [hhmm(b.start), b.label, b.client].filter(Boolean).join(' ')).join('; ')}</div>
      )}
      <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-2 text-sm">
        <span>
        {t(lang, 'tcPaid')}: {hrs(d.paidMinutes)} {t(lang, 'tcHours')}
        {d.overtimeMinutes + d.doubleTimeMinutes > 0 && (
          <span className="text-red-700"> · OT {hrs(d.overtimeMinutes)} / DT {hrs(d.doubleTimeMinutes)}</span>
        )}
        {owner && d.payCents != null && (
          <span className="text-zinc-600">
            {' '}
            · {usd(d.payCents)}
            {d.premiumCents ? ` + ${usd(d.premiumCents)} premiums` : ''}
          </span>
        )}
        {d.mealWaiver && <span className="text-zinc-600"> · {t(lang, 'tcMealWaivedTag')}</span>}
        </span>
        {!adjusting && (d.source === 'SQUARE' || d.source === 'DRAFT') && (
          <button disabled={busy} onClick={() => setAdjusting(true)} className="min-h-[44px] w-full rounded border border-zinc-400 min-h-[44px] px-3 py-1.5 text-sm disabled:opacity-50 sm:w-auto">
            {t(lang, 'tcAdjust')}
          </button>
        )}
      </div>
      {d.waiverOnFile && d.paidMinutes <= 360 && !card?.breaks.some((b) => b.kind === 'UNPAID') && (
        <div className="mt-2 rounded bg-emerald-50 px-2 py-1.5 text-sm text-emerald-800">{t(lang, 'tcWvDayOnFile')}</div>
      )}
      {!d.waiverOnFile && d.paidMinutes <= 360 && d.findings.some((f) => f.code === 'MEAL_PREMIUM_OWED' || f.code === 'MEAL_MISSING') && (
        <div className="mt-2 rounded-md border border-amber-300 bg-amber-50 px-3 py-2 text-sm text-amber-900">{t(lang, 'tcWvDayMissing')}</div>
      )}
      {(d.attentionReasons?.length ?? 0) > 0 || d.needsAttention ? (
        <div className="mt-2 rounded-md border border-amber-300 bg-amber-50 px-3 py-2 text-sm text-amber-900">
          <div className="font-medium">{t(lang, 'tcAttn')}</div>
          <ul className="mt-1 list-disc pl-5 text-xs">
            {d.attentionReasons.map((r) => <li key={r} className="break-words">{t(lang, `tcAttn${r}` as 'tcAttnMEAL_MISSING')}</li>)}
          </ul>
        </div>
      ) : d.findings.length === 0 && d.source !== 'NONE' ? (
        <div className="mt-2 text-xs text-emerald-700">{t(lang, 'tcClean')}</div>
      ) : null}
      {(d.workerAnswers ?? []).filter((a) => a.reason).map((a) => (
        <div key={`${a.kind}${a.index}`} className="mt-1 break-words text-sm text-zinc-700">
          {t(lang, 'tcWorkerSaid')} ({t(lang, a.kind === 'MEAL' ? 'tcBqMeal' : 'tcBqRest')}): {reasonLabel(lang, a.reason)}
        </div>
      ))}
      {d.status !== 'PROPOSED' && <div className="mt-2"><ObviousNote lang={lang} day={d} /></div>}
      {fixed && d.status === 'NEEDS_REVIEW' && <div className="mt-2 rounded bg-amber-50 px-2 py-1.5 text-sm text-amber-900">{t(lang, 'tcFixedNotice')}</div>}
      {d.note && <div className="mt-1 text-sm italic text-zinc-600">{d.note}</div>}
      {d.findings.length > 0 && (
        <ul className="mt-2 flex flex-col gap-1">
          {d.findings.map((f, i) => (
            <li key={i} className={`rounded px-2 py-1 text-xs ${SEV[f.severity]}`}>
              {findingText(lang, f)}
            </li>
          ))}
        </ul>
      )}
      <div className="mt-3 flex flex-col gap-2 sm:flex-row sm:flex-wrap sm:items-center [&>button]:w-full sm:[&>button]:w-auto">
        {d.status !== 'APPROVED' && (
          <>
            {workerDone ? (
              <button disabled={busy} onClick={() => post('approve', { ...base, onBehalf: false })} className="rounded bg-zinc-900 min-h-[44px] px-3 py-1.5 text-sm text-white disabled:opacity-50">
                {t(lang, 'tcApprove')}
              </button>
            ) : (
              <button disabled={busy} onClick={() => post('approve', { ...base, onBehalf: true })} className="rounded border border-zinc-400 min-h-[44px] px-3 py-1.5 text-sm disabled:opacity-50">
                {t(lang, 'tcApproveBehalf')}
              </button>
            )}
          </>
        )}
        {d.status === 'APPROVED' && (
          <button disabled={busy} onClick={() => post('reopen', base)} className="rounded border border-zinc-400 min-h-[44px] px-3 py-1.5 text-sm disabled:opacity-50">
            {t(lang, 'tcReopen')}
          </button>
        )}
        {d.source === 'DRAFT' && !voiding && (
          <button disabled={busy} onClick={() => setVoiding(true)} className="rounded border border-red-300 min-h-[44px] px-3 py-1.5 text-sm text-red-700 disabled:opacity-50">
            {t(lang, 'tcVoid')}
          </button>
        )}
        <label className="flex min-h-[44px] items-center gap-2 text-sm">
          <input className="h-5 w-5 shrink-0" type="checkbox" checked={d.restNotProvided} disabled={busy} onChange={(e) => post('rest-not-provided', { ...base, notProvided: e.target.checked })} />
          {t(lang, 'tcRestNot')}
        </label>
      </div>
      {d.source === 'SQUARE' && <div className="mt-2 text-xs text-zinc-500">{t(lang, 'tcVoidSquare')}</div>}
      {adjusting && (
        <AdjustPanel lang={lang} day={d} busy={busy} err={err}
          onClose={() => setAdjusting(false)}
          onConfirm={async (blocks, note, breaks) => {
            const first = blocks[0];
            const last = blocks[blocks.length - 1];
            if (await post('adjust', { ...base, start: first.start, end: last.end, note, blocks, breaks })) {
              setAdjusting(false);
              onFixed?.(d);
            }
          }} />
      )}
      {voiding && (
        <VoidPanel lang={lang} hint={t(lang, 'tcVoidHint')} busy={busy} err={err} onClose={() => setVoiding(false)}
          onConfirm={(reason) => post('void', { ...base, reason })} />
      )}
      {!voiding && !adjusting && err && <div className="mt-2 text-sm text-red-700">{err}</div>}
    </li>
  );
}

type Filter = 'pending' | 'approved' | 'attention' | 'all';

function PatternBanner({ lang, patterns }: { lang: Language; patterns: Pattern[] }) {
  const hot = patterns.filter((p) => p.level !== 'NONE');
  if (hot.length === 0) return null;
  return (
    <section aria-label={t(lang, 'tcPatternTitle')} className="mb-4 rounded-lg border border-zinc-200 bg-white p-3">
      <h2 className="mb-2 text-sm font-medium">{t(lang, 'tcPatternTitle')}</h2>
      <ul className="flex flex-wrap gap-2">
        {hot.map((p) => (
          <li key={p.providerId} className={`min-w-0 max-w-full break-words rounded-full px-3 py-1.5 text-sm ring-1 ${p.level === 'RED' ? 'bg-red-50 text-red-800 ring-red-300' : 'bg-amber-50 text-amber-900 ring-amber-300'}`}>
            <span className="font-medium">{p.name}</span> · {tf(lang, 'tcPatternDays', { n: String(p.flaggedDays) })}
          </li>
        ))}
      </ul>
    </section>
  );
}

export default function TimecardsApproval({ role, language, businessName }: { role: string; language: Language; businessName: string }) {
  setTcLanguage(language);
  const owner = role === 'OWNER';
  const [rows, setRows] = useState<DayView[] | null>(null);
  const [err, setErr] = useState('');
  const [filter, setFilter] = useState<Filter>('pending');
  const [period, setPeriod] = useState(30);
  const [emp, setEmp] = useState('');
  const [date, setDate] = useState('');
  const [fixedKeys, setFixedKeys] = useState<string[]>([]);
  const [notice, setNotice] = useState('');
  const [patterns, setPatterns] = useState<Pattern[]>([]);
  const keyOf = (d: DayView) => `${d.providerId}-${d.date}`;
  const onFixed = (d: DayView) => {
    setFixedKeys((k) => [...k, keyOf(d)]);
    setNotice(`${d.providerName} ${d.date}: ${t(language, 'tcFixedNotice')}`);
    setFilter('pending');
  };
  const load = useCallback(() => {
    tcFetch<DayView[]>(`queue?days=${period}&scope=all`).then(setRows).catch((e) => setErr(e.message));
  }, [period]);
  useEffect(load, [load]);
  useEffect(() => {
    tcFetch<Pattern[]>('patterns').then(setPatterns).catch(() => setPatterns([]));
  }, [rows]);
  const employees = useMemo(() => {
    const m = new Map<number, string>();
    rows?.forEach((d) => m.set(d.providerId, d.providerName));
    return [...m.entries()].sort((a, b) => a[1].localeCompare(b[1]));
  }, [rows]);
  const scoped = useMemo(
    () => (rows ?? []).filter((d) => (!emp || String(d.providerId) === emp) && (!date || d.date === date)),
    [rows, emp, date],
  );
  const live = scoped.filter((d) => d.source !== 'VOIDED');
  const pendingN = live.filter((d) => d.status !== 'APPROVED').length;
  const approvedN = live.filter((d) => d.status === 'APPROVED').length;
  const attentionN = live.filter((d) => d.needsAttention).length;
  const shown = live.filter((d) => filter === 'all' || (filter === 'attention' ? d.needsAttention : (filter === 'approved') === (d.status === 'APPROVED')));
  const voided = scoped.filter((d) => d.source === 'VOIDED');
  const chip = (on: boolean) => `min-h-[44px] rounded px-3 py-1.5 text-sm focus:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900 focus-visible:ring-offset-2 ${on ? 'bg-zinc-900 text-white' : 'border border-zinc-300'}`;
  const sel = 'min-h-[44px] w-full rounded border border-zinc-300 bg-white px-2 py-1.5 text-sm';
  return (
    <div>
        <>
          <a href="/payroll" className="mb-4 flex min-h-[56px] items-center justify-between gap-3 rounded-xl border-2 border-zinc-900 bg-white px-4 py-2 text-zinc-900 focus:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900 focus-visible:ring-offset-2">
            <span className="min-w-0">
              <span className="block font-semibold">{t(language, 'tcOpenPayroll')}</span>
              <span className="block text-xs text-zinc-600">{t(language, 'tcOpenPayrollHint')}</span>
            </span>
            <span aria-hidden className="text-xl">›</span>
          </a>
          <PatternBanner lang={language} patterns={patterns} />
          <div className="mb-3 flex flex-wrap gap-2">
            {([['pending', 'tcTabPending', pendingN], ['attention', 'tcTabAttention', attentionN], ['approved', 'tcTabApproved', approvedN], ['all', 'tcTabAll', pendingN + approvedN]] as const).map(([k, label, n]) => (
              <button key={k} onClick={() => setFilter(k)} aria-pressed={filter === k} className={chip(filter === k)}>
                {t(language, label)} ({n})
              </button>
            ))}
          </div>
          <div className="mb-4 grid grid-cols-1 gap-2 sm:grid-cols-4">
            <select aria-label={t(language, 'tcPeriod')} value={period} onChange={(e) => setPeriod(Number(e.target.value))} className={sel}>
              <option value={14}>{t(language, 'tcDays14')}</option>
              <option value={30}>{t(language, 'tcDays30')}</option>
              <option value={60}>{t(language, 'tcDays60')}</option>
            </select>
            <select aria-label="employee" value={emp} onChange={(e) => setEmp(e.target.value)} className={sel}>
              <option value="">{t(language, 'tcAllEmployees')}</option>
              {employees.map(([id, name]) => (
                <option key={id} value={id}>{name}</option>
              ))}
            </select>
            <input aria-label={t(language, 'tcDateSearch')} type="date" value={date} onChange={(e) => setDate(e.target.value)} className={sel} />
            <button onClick={() => { setEmp(''); setDate(''); setFilter('pending'); }} className="min-h-[44px] rounded border border-zinc-300 px-3 py-1.5 text-sm">
              {t(language, 'tcClearFilters')}
            </button>
          </div>
          {notice && <div role="status" className="mb-3 rounded bg-amber-50 px-3 py-2 text-sm text-amber-900">{notice}</div>}
          {err && <div className="text-sm text-red-700">{err}</div>}
          {rows && shown.length === 0 && <p className="text-sm text-zinc-500">{t(language, 'tcNothing')}{businessName ? ` ${tf(language, 'tcViewingBusiness', { name: businessName })}` : ''}</p>}
          <ul className="flex flex-col gap-3">
            {shown.map((d) => <DayCard key={keyOf(d)} d={d} owner={owner} lang={language} onChange={load} onFixed={onFixed} fixed={fixedKeys.includes(keyOf(d))} />)}
          </ul>
          {voided.length > 0 && (
            <details className="mt-4">
              <summary className="min-h-[44px] cursor-pointer text-sm text-zinc-600">{t(language, 'tcVoidedList')} ({voided.length})</summary>
              <ul className="mt-2 flex flex-col gap-2">
                {voided.map((d) => <DayCard key={`${d.providerId}-${d.date}`} d={d} owner={owner} lang={language} onChange={load} />)}
              </ul>
            </details>
          )}
        </>
    </div>
  );
}
