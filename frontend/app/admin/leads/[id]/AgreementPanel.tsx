'use client';

import Link from 'next/link';
import { useCallback, useEffect, useState } from 'react';
import { Spinner } from '../../../components/Spinner';
import { balance, day, defaultDeposit, defaultDueDate, draftError, addDays, listPrice, usd, type AgreementDraft } from '../../../lib/agreement';
import { t, tf } from '../../../lib/i18n';
import type { Agreement, AgreementPanelDto, AgreementStatus, Language } from '../../../lib/types';
import { isBasicCourse, upcomingBasicDates } from './basicCourseDates';
import ScheduleAPreview from './ScheduleAPreview';

const TONE: Record<AgreementStatus | 'NONE', string> = {
  NONE: 'bg-zinc-100 text-zinc-600',
  DRAFT: 'bg-zinc-100 text-zinc-600',
  SENT: 'bg-blue-100 text-blue-800',
  VIEWED: 'bg-amber-100 text-amber-900',
  SIGNED: 'bg-green-100 text-green-800',
  DECLINED: 'bg-red-100 text-red-800',
  EXPIRED: 'bg-red-100 text-red-800',
  VOIDED: 'bg-zinc-100 text-zinc-500',
};
const KNOWN_ERRORS = ['NOT_CONNECTED', 'CATALOG', 'LIMIT', 'ALREADY_SIGNED', 'BUSY', 'SIGNNOW',
  'STUDENT_NAME', 'STUDENT_EMAIL', 'CERTIFICATE_NAME', 'COURSE', 'START_DATE', 'TUITION', 'DEPOSIT', 'BALANCE_DUE_DATE'];

// text-base on phones keeps iOS from zooming into the field on focus.
const input = 'w-full min-w-0 rounded border border-zinc-300 bg-white px-2 py-2 text-base focus:border-zinc-500 focus:outline-none sm:py-1.5 sm:text-sm';
const primary = 'inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40 sm:py-2';
const secondary = 'inline-flex items-center justify-center gap-2 rounded px-4 py-2.5 text-sm ring-1 ring-zinc-300 hover:bg-zinc-50 disabled:opacity-40 sm:py-2';

const FIELD_CODES: Record<keyof AgreementDraft, string> = {
  studentName: 'STUDENT_NAME', studentEmail: 'STUDENT_EMAIL', certificateName: 'CERTIFICATE_NAME', courseSlug: 'COURSE',
  startDate: 'START_DATE', tuition: 'TUITION', deposit: 'DEPOSIT', balanceDueDate: 'BALANCE_DUE_DATE',
};

type Failure = { code: string; detail: string | null };
type Busy = 'create' | 'preview' | 'check' | 'revoke' | null;

async function failureOf(res: Response): Promise<Failure> {
  const body = await res.json().catch(() => null) as { code?: string; message?: string } | null;
  return { code: body?.code && KNOWN_ERRORS.includes(body.code) ? body.code : 'OTHER', detail: body?.message ?? null };
}

function errorText(language: Language | null, f: Failure): string {
  const text = t(language, `agrErr_${f.code}` as 'agrErr_OTHER');
  // SignNow's own words say what to fix.
  return f.code === 'SIGNNOW' && f.detail ? `${text} ${f.detail}` : text;
}

/** "Dec 7, 2026 at 11:42 AM PST": the moment the student signed, in the salon's time zone. */
function stamp(iso: string, language: Language | null): string {
  const locale = language === 'RU' ? 'ru-RU' : 'en-US';
  const opts = { timeZone: 'America/Los_Angeles' } as const;
  const date = new Date(iso).toLocaleDateString(locale, { ...opts, month: 'short', day: 'numeric', year: 'numeric' });
  const time = new Date(iso).toLocaleTimeString(locale, { ...opts, hour: 'numeric', minute: '2-digit', timeZoneName: 'short' });
  return `${date} ${t(language, 'agrAtTime')} ${time}`;
}

function Badge({ agreement, language }: { agreement: Agreement | null; language: Language | null }) {
  const status = agreement?.status ?? 'NONE';
  const signed = agreement?.status === 'SIGNED' && agreement.signedAt
    ? ` ${new Date(agreement.signedAt).toLocaleDateString(language === 'RU' ? 'ru-RU' : 'en-US', { month: 'short', day: 'numeric', year: 'numeric', timeZone: 'America/Los_Angeles' })}`
    : '';
  return <span data-testid="agreement-status" className={`rounded-full px-2.5 py-1 text-xs font-semibold ${TONE[status]}`}>{t(language, `agrStatus_${status}`)}{signed}</span>;
}

const DOT: Record<AgreementStatus, string> = {
  DRAFT: 'bg-zinc-400', SENT: 'bg-blue-500', VIEWED: 'bg-amber-500', SIGNED: 'bg-green-600',
  DECLINED: 'bg-red-600', EXPIRED: 'bg-red-600', VOIDED: 'bg-zinc-400',
};

/** One agreement of the student: course and date, then whether and exactly when it was signed. */
function AgreementCard({ agreement, selected, language, locale, onSelect }: {
  agreement: Agreement; selected: boolean; language: Language | null; locale: string; onSelect: () => void;
}) {
  const signed = agreement.status === 'SIGNED';
  return (
    <button type="button" aria-pressed={selected} onClick={onSelect} data-testid="agreement-card"
      className={`flex min-w-0 flex-col gap-1 rounded-lg px-3 py-2.5 text-left ring-1 ${selected ? 'bg-zinc-100 ring-zinc-500' : 'ring-zinc-300 hover:bg-zinc-50'}`}>
      <span className="break-words text-sm font-medium text-zinc-900">{agreement.courseName} · {day(agreement.startDate, locale)}</span>
      <span className={`flex items-start gap-2 text-xs ${signed ? 'font-medium text-green-800' : 'text-zinc-600'}`}>
        <span aria-hidden className={`mt-1 h-2 w-2 shrink-0 rounded-full ${DOT[agreement.status]}`} />
        <span className="min-w-0 break-words">
          {signed && agreement.signedAt
            ? `${t(language, 'agrStatus_SIGNED')} ${stamp(agreement.signedAt, language)}`
            : t(language, `agrHint_${agreement.status}` as 'agrHint_SENT')}
        </span>
      </span>
    </button>
  );
}

function Terms({ rows }: { rows: [string, string][] }) {
  return (
    <dl className="grid grid-cols-[minmax(0,2fr)_minmax(0,3fr)] gap-x-3 gap-y-1 text-sm">
      {rows.map(([label, value]) => (
        <div key={label} className="contents">
          <dt className="text-zinc-500">{label}</dt>
          <dd className="break-words text-zinc-900">{value}</dd>
        </div>
      ))}
    </dl>
  );
}

export default function AgreementPanel({ leadId, defaultName, language, isOwner, onChanged }: {
  leadId: number; defaultName: string | null; language: Language | null; isOwner: boolean; onChanged: () => void;
}) {
  const [panel, setPanel] = useState<AgreementPanelDto | null>(null);
  const [loadFailed, setLoadFailed] = useState(false);
  const [draft, setDraft] = useState<AgreementDraft | null>(null);
  // Values the person has typed are never overwritten by a calculated default.
  const [typed, setTyped] = useState<{ tuition?: boolean; deposit?: boolean; due?: boolean }>({});
  const [confirming, setConfirming] = useState(false);
  const [revoking, setRevoking] = useState(false);
  const [busy, setBusy] = useState<Busy>(null);
  const [error, setError] = useState<Failure | null>(null);
  const [copied, setCopied] = useState(false);
  const base = `/api/leads/${leadId}/agreements`;
  const locale = language === 'RU' ? 'ru-RU' : 'en-US';

  const load = useCallback(() => fetch(`/api/leads/${leadId}/agreements`, { cache: 'no-store' })
    .then(async (res) => {
      if (!res.ok) throw new Error('load');
      setPanel(await res.json() as AgreementPanelDto);
      setLoadFailed(false);
    })
    .catch(() => setLoadFailed(true)), [leadId]);

  useEffect(() => { void load(); }, [load]);

  // One student can have any number of agreements: each course and start date is its own line, newest first.
  const groupKey = (a: Agreement) => `${a.courseSlug ?? a.courseName}|${a.startDate}`;
  const groups: Agreement[][] = [];
  for (const a of panel?.agreements ?? []) {
    const g = groups.find((x) => groupKey(x[0]) === groupKey(a));
    if (g) g.push(a); else groups.push([a]);
  }
  const [focus, setFocus] = useState<string | null>(null);
  const [fresh, setFresh] = useState(false);
  const shown = groups.find((g) => groupKey(g[0]) === focus) ?? groups[0] ?? [];
  const latest = shown[0] ?? null;
  const earlier = shown.slice(1);
  // The newest agreement of the whole lead supplies the student's name and email for another agreement.
  const newest = panel?.agreements[0] ?? null;
  const live = latest?.status === 'SENT' || latest?.status === 'VIEWED';

  function openForm(another = false) {
    if (!panel) return;
    const d = panel.defaults;
    // A new version starts from the agreement in view; another agreement starts empty for the same student.
    const base = another ? null : latest;
    const who = another ? newest : latest;
    const name = who?.studentName ?? defaultName ?? d.studentName ?? '';
    const future = base && base.startDate > d.today;
    setFresh(another);
    setDraft({
      studentName: name,
      studentEmail: who?.studentEmail ?? d.studentEmail ?? '',
      certificateName: who && who.certificateName !== who.studentName ? who.certificateName : '',
      courseSlug: panel.courses.find((c) => c.slug === base?.courseSlug || c.name === base?.courseName)?.slug ?? '',
      startDate: future ? base.startDate : '',
      tuition: base ? String(base.tuition) : '',
      deposit: base ? String(base.deposit) : String(d.deposit),
      balanceDueDate: future && base.balanceDueDate >= d.today ? base.balanceDueDate : '',
    });
    setTyped(base ? { tuition: true, deposit: true, due: Boolean(future) } : {});
    setConfirming(false);
    setRevoking(false);
    setError(null);
  }

  function change(field: keyof AgreementDraft, value: string) {
    if (!draft || !panel) return;
    const next = { ...draft, [field]: value };
    const marks = { ...typed };
    if (field === 'tuition') marks.tuition = value !== '';
    if (field === 'deposit') marks.deposit = value !== '';
    if (field === 'balanceDueDate') marks.due = value !== '';
    if (field === 'courseSlug') {
      next.tuition = listPrice(panel.courses.find((c) => c.slug === value)?.price);
      marks.tuition = false;
    }
    if ((field === 'courseSlug' || field === 'tuition') && !marks.deposit) {
      next.deposit = defaultDeposit(next.tuition, panel.defaults.deposit);
    }
    if (field === 'startDate' && !marks.due) {
      next.balanceDueDate = defaultDueDate(value, panel.defaults.today, panel.defaults.balanceDaysBeforeStart);
    }
    setDraft(next);
    setTyped(marks);
    setError(null);
  }

  function body(v: AgreementDraft) {
    return JSON.stringify({ ...v, certificateName: v.certificateName.trim() || null, tuition: Number(v.tuition), deposit: Number(v.deposit) });
  }

  async function request(kind: Exclude<Busy, null>, url: string, payload?: string): Promise<boolean> {
    setBusy(kind);
    setError(null);
    try {
      const res = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: payload });
      if (!res.ok) {
        setError(await failureOf(res));
        return false;
      }
      return true;
    } catch {
      setError({ code: 'OTHER', detail: null });
      return false;
    } finally {
      setBusy(null);
    }
  }

  async function review(e: React.FormEvent) {
    e.preventDefault();
    if (!draft || !panel) return;
    const code = draftError(draft, panel.defaults.today);
    if (code) { setError({ code, detail: null }); return; }
    if (await request('preview', `${base}/preview`, body(draft))) setConfirming(true);
  }

  async function create() {
    if (!draft) return;
    const done = await request('create', base, body(draft));
    // The list also shows what changed when creating failed halfway (an old version already revoked).
    await load();
    if (done) { setDraft(null); setConfirming(false); setFocus(null); setFresh(false); onChanged(); }
  }

  async function check(a: Agreement) {
    await request('check', `${base}/${a.id}/refresh`);
    await load();
    onChanged();
  }

  async function revoke(a: Agreement) {
    await request('revoke', `${base}/${a.id}/void`);
    setRevoking(false);
    await load();
    onChanged();
  }

  async function copy(link: string) {
    try {
      await navigator.clipboard.writeText(link);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      // No clipboard access: the link field below can be selected by hand.
      document.getElementById('agreement-link')?.focus();
    }
  }

  const rows = (a: { studentName: string; studentEmail: string; certificateName: string; courseName: string; startDate: string; tuition: number; deposit: number; balance: number; balanceDueDate: string }): [string, string][] => [
    [t(language, 'agrStudentName'), a.studentName],
    [t(language, 'agrStudentEmail'), a.studentEmail],
    [t(language, 'agrCertificate'), a.certificateName],
    [t(language, 'agrCourse'), a.courseName],
    [t(language, 'agrStart'), day(a.startDate, locale)],
    [t(language, 'agrTuition').replace(', $', ''), usd(a.tuition)],
    [t(language, 'agrDeposit').replace(', $', ''), usd(a.deposit)],
    [t(language, 'agrBalance'), usd(a.balance)],
    [t(language, 'agrDue'), day(a.balanceDueDate, locale)],
  ];

  const rest = draft ? balance(draft.tuition, draft.deposit) : null;
  const course = draft ? panel?.courses.find((c) => c.slug === draft.courseSlug) ?? null : null;
  const schedule = course && panel?.courseDate ? <ScheduleAPreview course={course} date={panel.courseDate} /> : null;
  const label = (key: keyof AgreementDraft, text: string, props: React.InputHTMLAttributes<HTMLInputElement>) => (
    <label className="min-w-0 text-sm">
      <span className="mb-1 block text-zinc-600">{text}</span>
      <input
        name={`agreement-${key}`} value={draft?.[key] ?? ''} onChange={(e) => change(key, e.target.value)}
        aria-invalid={error?.code === FIELD_CODES[key]} className={`${input} ${error?.code === FIELD_CODES[key] ? 'border-red-500' : ''}`} {...props}
      />
    </label>
  );

  return (
    <section className="flex min-w-0 flex-col gap-3 rounded-lg p-4 ring-1 ring-zinc-200" data-testid="lead-agreement">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-sm font-semibold text-zinc-900">{t(language, 'agrTitle')}</h2>
        {panel && <Badge agreement={latest} language={language} />}
      </div>

      {!panel && !loadFailed && <p className="flex items-center gap-2 text-sm text-zinc-500"><Spinner className="h-4 w-4" />{t(language, 'agrLoading')}</p>}
      {loadFailed && (
        <div className="flex flex-wrap items-center gap-3 text-sm text-red-700">
          <span role="alert">{t(language, 'agrLoadError')}</span>
          <button type="button" className={secondary} onClick={() => { setLoadFailed(false); void load(); }}>{t(language, 'agrRetry')}</button>
        </div>
      )}

      {panel?.problem && (
        <div role="alert" className="rounded-lg bg-amber-50 p-3 text-sm text-amber-900 ring-1 ring-amber-200">
          <p>{t(language, `agrErr_${panel.problem}`)}</p>
          {panel.problem !== 'LIMIT' && (isOwner
            ? <Link href="/owner/settings/signnow" className="mt-1 inline-block py-1 font-medium underline">{t(language, 'agrSettings')}</Link>
            : <p>{t(language, 'agrAskOwner')}</p>)}
        </div>
      )}

      {groups.length > 0 && !draft && (
        <div className="flex flex-col gap-2" role="group" aria-label={t(language, 'agrPick')}>
          {groups.length > 1 && (
            <>
              <p className="text-xs font-medium text-zinc-600" data-testid="agreement-summary">
                {tf(language, 'agrSummary', { signed: groups.filter((g) => g[0].status === 'SIGNED').length, total: groups.length })}
              </p>
              <div className="grid gap-2 sm:grid-cols-2">
                {groups.map((g) => (
                  <AgreementCard key={groupKey(g[0])} agreement={g[0]} selected={g === shown} language={language} locale={locale}
                    onSelect={() => setFocus(groupKey(g[0]))} />
                ))}
              </div>
            </>
          )}
          {!panel?.problem && <button type="button" className={`${secondary} sm:self-start`} disabled={busy !== null} onClick={() => openForm(true)}>+ {t(language, 'agrAnother')}</button>}
        </div>
      )}

      {latest && !draft && (
        <>
          <Terms rows={rows(latest)} />
          {latest.status === 'SIGNED' && latest.signedAt && (
            <p className="text-sm font-medium text-green-800" data-testid="agreement-signed-at">{t(language, 'agrSignedOn')} {stamp(latest.signedAt, language)}</p>
          )}
          {latest.status === 'SIGNED' && latest.courseSlug && (
            <p className="text-sm text-zinc-600" data-testid="agreement-promo">
              Promotional photos and video: {latest.promoConsent === null ? 'see the signed PDF' : latest.promoConsent ? 'agreed' : 'not agreed'}
            </p>
          )}
          {latest.lastError && <p className="break-words text-xs text-amber-700">{latest.lastError}</p>}
          {latest.signingLink && (
            <label className="text-sm">
              <span className="mb-1 block text-zinc-600">{t(language, 'agrLinkLabel')}</span>
              <input id="agreement-link" readOnly value={latest.signingLink} onFocus={(e) => e.target.select()} className={`${input} text-zinc-600`} />
            </label>
          )}
          <div className="flex flex-col gap-2 sm:flex-row sm:flex-wrap">
            {latest.signingLink && <button type="button" className={primary} onClick={() => void copy(latest.signingLink as string)}>{t(language, copied ? 'agrCopied' : 'agrCopy')}</button>}
            {latest.hasSignedPdf && <a className={`${primary} text-white!`} href={`${base}/${latest.id}/pdf`} target="_blank" rel="noreferrer">{t(language, 'agrOpenPdf')}</a>}
            {live && (
              <button type="button" className={secondary} disabled={busy !== null} onClick={() => void check(latest)}>
                {busy === 'check' && <Spinner className="h-4 w-4" />}{t(language, 'agrCheck')}
              </button>
            )}
            {!panel?.problem && <button type="button" className={secondary} disabled={busy !== null} onClick={() => openForm()}>{t(language, latest.status === 'VOIDED' ? 'agrCreate' : 'agrNewVersion')}</button>}
            {(live || latest.status === 'DECLINED' || latest.status === 'EXPIRED') && !revoking && (
              <button type="button" className={`${secondary} text-red-700 sm:ml-auto`} disabled={busy !== null} onClick={() => setRevoking(true)}>{t(language, 'agrRevoke')}</button>
            )}
          </div>
          {revoking && (
            <div className="flex flex-col gap-2 rounded-lg bg-red-50 p-3 text-sm text-red-900 sm:flex-row sm:items-center">
              <span className="sm:mr-auto">{t(language, 'agrRevokeAsk')}</span>
              <button type="button" className={`${primary} bg-red-700`} disabled={busy !== null} onClick={() => void revoke(latest)}>
                {busy === 'revoke' && <Spinner className="h-4 w-4" />}{t(language, 'agrRevokeConfirm')}
              </button>
              <button type="button" className={`${secondary} bg-white`} disabled={busy !== null} onClick={() => setRevoking(false)}>{t(language, 'agrCancel')}</button>
            </div>
          )}
        </>
      )}

      {panel && !latest && !draft && (
        <button type="button" className={`${primary} sm:self-start`} disabled={panel.problem !== null} onClick={() => openForm()}>{t(language, 'agrCreate')}</button>
      )}

      {panel && draft && !confirming && (
        <form onSubmit={review} noValidate className="flex min-w-0 flex-col gap-3">
          <div className="grid min-w-0 gap-3 sm:grid-cols-2">
            {label('studentName', t(language, 'agrStudentName'), { maxLength: 60, autoComplete: 'off' })}
            {label('studentEmail', t(language, 'agrStudentEmail'), { type: 'email', maxLength: 60, autoComplete: 'off' })}
            <label className="min-w-0 text-sm sm:col-span-2">
              <span className="mb-1 block text-zinc-600">{t(language, 'agrCourse')}</span>
              <select name="agreement-courseSlug" value={draft.courseSlug} onChange={(e) => change('courseSlug', e.target.value)} className={`${input} ${error?.code === 'COURSE' ? 'border-red-500' : ''}`}>
                <option value="">{t(language, 'agrCoursePick')}</option>
                {panel.courses.map((c) => <option key={c.slug} value={c.slug}>{c.name}{c.price === null ? '' : ` · ${usd(c.price)}`}</option>)}
              </select>
            </label>
            {schedule && <div className="min-w-0 sm:col-span-2">{schedule}</div>}
            {label('startDate', t(language, 'agrStart'), { type: 'date', min: addDays(panel.defaults.today, 1) })}
            {label('balanceDueDate', t(language, 'agrDue'), { type: 'date', min: panel.defaults.today, max: draft.startDate || undefined })}
            {course && isBasicCourse(course.name) && upcomingBasicDates(panel.defaults.today).length > 0 && (
              <div className="min-w-0 text-sm sm:col-span-2" data-testid="agreement-basic-dates">
                <span className="mb-1 block text-zinc-600">Basic course dates 2027 (tap to set the start date)</span>
                <div className="flex flex-wrap gap-1.5">
                  {upcomingBasicDates(panel.defaults.today).map((d) => (
                    <button key={d.start} type="button" aria-pressed={draft.startDate === d.start} onClick={() => change('startDate', d.start)}
                      className={`min-h-9 rounded-full px-3 py-1 text-xs font-medium ring-1 ${draft.startDate === d.start ? 'bg-zinc-900 text-white ring-zinc-900' : 'bg-white text-zinc-700 ring-zinc-300 hover:bg-zinc-50'}`}>
                      {d.label}
                    </button>
                  ))}
                </div>
              </div>
            )}
          </div>
          <div className="grid grid-cols-3 items-end gap-2">
            {label('tuition', t(language, 'agrTuition'), { type: 'number', inputMode: 'decimal', min: 0, step: 'any' })}
            {label('deposit', t(language, 'agrDeposit'), { type: 'number', inputMode: 'decimal', min: 0, step: 'any' })}
            <div className="min-w-0 text-sm">
              <span className="mb-1 block text-zinc-600">{t(language, 'agrBalance')}</span>
              <output data-testid="agreement-balance" className="block rounded bg-zinc-100 px-2 py-2 text-base font-semibold tabular-nums sm:py-1.5 sm:text-sm">{rest === null ? '-' : usd(rest)}</output>
            </div>
          </div>
          {label('certificateName', t(language, 'agrCertificate'), { maxLength: 60, placeholder: draft.studentName, autoComplete: 'off' })}
          {error && <p role="alert" className="break-words text-sm text-red-700">{errorText(language, error)}</p>}
          <div className="flex flex-col gap-2 sm:flex-row">
            <button type="submit" className={primary} disabled={busy !== null}>
              {busy === 'preview' && <Spinner className="h-4 w-4" />}{t(language, 'agrReview')}
            </button>
            <button type="button" className={secondary} onClick={() => { setDraft(null); setError(null); }}>{t(language, 'agrCancel')}</button>
          </div>
        </form>
      )}

      {draft && confirming && rest !== null && (
        <div className="flex min-w-0 flex-col gap-3 rounded-lg bg-zinc-50 p-3">
          <h3 className="text-sm font-semibold">{t(language, 'agrConfirmTitle')}</h3>
          <Terms rows={rows({ ...draft, courseName: course?.name ?? '', certificateName: draft.certificateName.trim() || draft.studentName, tuition: Number(draft.tuition), deposit: Number(draft.deposit), balance: rest })} />
          {schedule}
          <p className="text-sm text-zinc-600">{t(language, 'agrConfirmNote')}</p>
          {live && !fresh && <p className="text-sm font-medium text-amber-800">{t(language, 'agrReplaceNote')}</p>}
          {latest?.status === 'SIGNED' && !fresh && <p className="text-sm font-medium text-amber-800">{t(language, 'agrKeepSignedNote')}</p>}
          {error && <p role="alert" className="break-words text-sm text-red-700">{errorText(language, error)}</p>}
          <div className="flex flex-col gap-2 sm:flex-row">
            <button type="button" className={primary} disabled={busy !== null} onClick={() => void create()}>
              {busy === 'create' && <Spinner className="h-4 w-4" />}{t(language, busy === 'create' ? 'agrCreating' : 'agrCreate')}
            </button>
            <button type="button" className={secondary} disabled={busy !== null} onClick={() => { setConfirming(false); setError(null); }}>{t(language, 'agrBack')}</button>
          </div>
        </div>
      )}

      {!draft && error && <p role="alert" className="break-words text-sm text-red-700">{errorText(language, error)}</p>}

      {earlier.length > 0 && !draft && (
        <details className="text-sm">
          <summary className="cursor-pointer py-1 text-zinc-600">{t(language, 'agrHistory')} ({earlier.length})</summary>
          <ul className="mt-2 flex flex-col gap-2">
            {earlier.map((a) => (
              <li key={a.id} className="flex flex-col gap-1 rounded-lg p-2 ring-1 ring-zinc-200">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="font-medium">{t(language, 'agrVersion')} {a.version}</span>
                  <Badge agreement={a} language={language} />
                </div>
                <p className="break-words text-zinc-600">{a.courseName} · {day(a.startDate, locale)} · {usd(a.tuition)}</p>
                {a.hasSignedPdf && <a className="py-1 font-medium underline" href={`${base}/${a.id}/pdf`} target="_blank" rel="noreferrer">{t(language, 'agrOpenPdf')}</a>}
              </li>
            ))}
          </ul>
        </details>
      )}

      {panel?.invites.warning && (
        <p className="text-xs text-amber-700">{tf(language, 'agrInvites', { used: panel.invites.used, limit: panel.invites.blockAt })}</p>
      )}
    </section>
  );
}
