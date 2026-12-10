'use client';

import { useEffect, useState } from 'react';
import { hhmm, hrs, type DayView } from '../../lib/timecards';
import BreakQuestions, { complete, initStates, toPayload, type QState } from '../../timecards/BreakQuestions';
import DayEditor from '../../timecards/DayEditor';

export default function ConfirmDay({ token }: { token: string }) {
  const [day, setDay] = useState<DayView | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [qs, setQs] = useState<QState[]>([]);
  const [busy, setBusy] = useState(false);
  const [done, setDone] = useState(false);

  useEffect(() => {
    fetch(`/api/public-timecards/${encodeURIComponent(token)}`)
      .then(async (r) => {
        if (!r.ok) throw new Error(r.status === 404 ? 'This link has expired. Open the salon app to confirm your hours.' : 'Could not load your hours.');
        const dv = (await r.json()) as DayView;
        setDay(dv);
        setQs(initStates(dv.breakQuestions ?? [], dv.workerAnswers ?? []));
      })
      .catch((e: Error) => setError(e.message));
  }, [token]);

  const base = `/api/public-timecards/${encodeURIComponent(token)}`;
  async function post(path: string, body: object): Promise<DayView> {
    const r = await fetch(`${base}/${path}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
    if (!r.ok) {
      let msg = r.status === 404 ? 'This link has expired. Open the salon app to confirm your hours.' : 'Could not save your hours.';
      try {
        msg = (await r.json()).message || msg;
      } catch {
        /* not JSON */
      }
      throw new Error(msg);
    }
    return (await r.json()) as DayView;
  }

  async function confirm() {
    setBusy(true);
    setError(null);
    try {
      const r = await fetch(`/api/public-timecards/${encodeURIComponent(token)}/confirm`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ restsTaken: !qs.some((x) => x.kind === 'REST' && x.answer === 'NO'), answers: toPayload(day!.date, qs) }),
      });
      if (!r.ok) {
        let msg = 'Could not confirm. Open the salon app to edit your hours.';
        try {
          msg = (await r.json()).message || msg;
        } catch {
          /* not JSON */
        }
        throw new Error(msg);
      }
      setDone(true);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  if (error && !day) return <p className="rounded-lg bg-red-50 p-4 text-sm text-red-800">{error}</p>;
  if (!day) return <p className="text-sm text-gray-500">Loading...</p>;
  if (day.status === 'VOIDED') {
    return <p className="rounded-lg bg-gray-50 p-4 text-sm text-gray-700">This shift for {day.date} was cancelled. Nothing to confirm.</p>;
  }
  const approved = day.status === 'APPROVED' || day.status === 'CONFIRMED_PENDING_WRITE';
  if (day.source === 'DRAFT' && !approved) {
    const today = new Intl.DateTimeFormat('en-CA', { timeZone: 'America/Los_Angeles' }).format(new Date());
    return (
      <div className="space-y-3">
        <h1 className="text-xl font-semibold">Confirm your hours</h1>
        <p className="text-sm text-gray-600">{day.date}</p>
        <DayEditor lang="EN" day={day} isToday={day.date === today} waiverSigned={false}
          save={(blocks, removed) => post('blocks', { date: day.date, blocks, removed })}
          submit={(body) => post('confirm', body)} />
      </div>
    );
  }
  if (done || day.status === 'WORKER_CONFIRMED' || approved) {
    return <p className="rounded-lg bg-green-50 p-4 text-sm text-green-800">Thank you, your hours for {day.date} are confirmed.</p>;
  }

  return (
    <div className="space-y-4">
      <h1 className="text-xl font-semibold">Confirm your hours</h1>
      <p className="text-sm text-gray-600">{day.date}</p>
      {day.timecards.map((c, i) => (
        <div key={i} className="rounded-lg border p-3 text-sm">
          <div className="font-medium">
            {hhmm(c.start)} to {hhmm(c.end)}
          </div>
          {c.breaks.map((b, j) => (
            <div key={j} className="text-gray-600">
              {b.kind === 'UNPAID' ? 'Meal break' : 'Rest break'} {hhmm(b.start)} to {hhmm(b.end)}
            </div>
          ))}
        </div>
      ))}
      <p className="text-sm">Paid time: {hrs(day.paidMinutes)} h</p>
      {day.breakQuestions && day.breakQuestions.length > 0 && (
        <BreakQuestions lang="EN" questions={day.breakQuestions} states={qs} onChange={setQs} />
      )}
      {error && <p className="text-sm text-red-700">{error}</p>}
      <button onClick={confirm} disabled={busy || !complete(qs)} className="min-h-[48px] w-full rounded-lg bg-black px-4 py-3 text-white focus:outline-none focus-visible:ring-2 focus-visible:ring-black focus-visible:ring-offset-2 disabled:opacity-50">
        {busy ? 'Saving...' : 'These hours are correct'}
      </button>
      <p className="text-xs text-gray-500">Something is off? Open the salon app, My hours, and edit the day.</p>
    </div>
  );
}
