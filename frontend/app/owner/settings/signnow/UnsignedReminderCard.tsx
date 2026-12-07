'use client';

import { useState } from 'react';
import { api } from '../../../lib/api';
import { Spinner } from '../../../components/Spinner';
import type { AgreementReminderSettings } from '../../../lib/types';

const input = 'w-24 rounded border border-zinc-300 bg-white px-2 py-2 text-base focus:border-zinc-500 focus:outline-none sm:py-1.5 sm:text-sm';

/** The Telegram reminder to the staff chat when an agreement was sent and is still not signed. */
export default function UnsignedReminderCard({ initial }: { initial: AgreementReminderSettings }) {
  const [saved, setSaved] = useState(initial);
  const [enabled, setEnabled] = useState(initial.enabled);
  const [hours, setHours] = useState(String(initial.hours));
  const [repeat, setRepeat] = useState(initial.repeatHours > 0);
  const [repeatHours, setRepeatHours] = useState(String(initial.repeatHours > 0 ? initial.repeatHours : 48));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');

  const h = Number(hours);
  const r = repeat ? Number(repeatHours) : 0;
  const valid = Number.isInteger(h) && h >= 1 && h <= 720 && Number.isInteger(r) && r >= (repeat ? 1 : 0) && r <= 720;
  const changed = enabled !== saved.enabled || h !== saved.hours || r !== saved.repeatHours;

  async function save() {
    setBusy(true);
    setError('');
    setDone('');
    try {
      const next = await api.saveAgreementReminder({ enabled, hours: h, repeatHours: r });
      setSaved(next);
      setDone('Saved.');
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not save');
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="mt-4 flex min-w-0 flex-col gap-3 rounded-lg p-4 ring-1 ring-zinc-200" data-testid="unsigned-reminder">
      <h2 className="text-sm font-semibold text-zinc-900">Reminder when an agreement is not signed</h2>
      <p className="text-sm text-zinc-600">
        The Telegram staff chat gets a message with a button to the lead when an agreement was sent and the student has not signed it.
        Signed, revoked and declined agreements are never reminded.
      </p>
      <label className="flex items-center gap-2 text-sm text-zinc-900" htmlFor="reminder-enabled">
        <input id="reminder-enabled" type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} className="h-4 w-4" />
        Send the reminder
      </label>
      <div className={`flex flex-col gap-3 ${enabled ? '' : 'opacity-50'}`}>
        <label className="flex flex-wrap items-center gap-2 text-sm text-zinc-900" htmlFor="reminder-hours">
          Remind after
          <input id="reminder-hours" inputMode="numeric" className={input} value={hours} disabled={!enabled} onChange={(e) => setHours(e.target.value)} />
          hours without a signature
        </label>
        <label className="flex items-center gap-2 text-sm text-zinc-900" htmlFor="reminder-repeat">
          <input id="reminder-repeat" type="checkbox" checked={repeat} disabled={!enabled} onChange={(e) => setRepeat(e.target.checked)} className="h-4 w-4" />
          Remind again until it is signed
        </label>
        {repeat && (
          <label className="flex flex-wrap items-center gap-2 pl-6 text-sm text-zinc-900" htmlFor="reminder-repeat-hours">
            Every
            <input id="reminder-repeat-hours" inputMode="numeric" className={input} value={repeatHours} disabled={!enabled} onChange={(e) => setRepeatHours(e.target.value)} />
            hours
          </label>
        )}
      </div>
      {!valid && <p role="alert" className="text-sm text-red-700">Use whole hours from 1 to 720.</p>}
      {error && <p role="alert" className="break-words text-sm text-red-700">{error}</p>}
      {done && !changed && <p role="status" className="text-sm text-green-700">{done}</p>}
      <div>
        <button type="button" onClick={save} disabled={busy || !valid || !changed}
          className="inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40 sm:py-2">
          {busy && <Spinner className="h-4 w-4" />}Save
        </button>
      </div>
    </section>
  );
}
