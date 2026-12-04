'use client';

import { useState } from 'react';
import { api } from '../../../lib/api';
import { Spinner } from '../../../components/Spinner';
import type { SignNowAgreementSettings } from '../../../lib/types';

const SECONDARY = 'inline-flex items-center justify-center gap-2 rounded border border-zinc-300 px-4 py-2 text-sm font-medium text-zinc-800 disabled:opacity-50';

export default function AgreementTemplateCard({ initial }: { initial: SignNowAgreementSettings }) {
  const [state, setState] = useState(initial);
  const [busy, setBusy] = useState<'trial' | 'check' | 'delete' | null>(null);
  const [course, setCourse] = useState('');
  const [error, setError] = useState('');
  const [done, setDone] = useState('');

  async function run(kind: 'trial' | 'check' | 'delete', call: () => Promise<SignNowAgreementSettings>, message: string) {
    setBusy(kind);
    setError('');
    setDone('');
    try {
      setState(await call());
      setDone(message);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Request failed');
    } finally {
      setBusy(null);
    }
  }

  const trial = state.trial;

  return (
    <section className="mt-4 flex min-w-0 flex-col gap-3 rounded-lg p-4 ring-1 ring-zinc-200">
      <h2 className="text-sm font-semibold text-zinc-900">Enrollment agreement</h2>
      <p className="text-sm text-zinc-600">
        Every agreement gets its own PDF: the agreement text and Schedule A, made from the course page on the website.
      </p>
      {state.catalogProblem && <p role="alert" className="break-words text-sm text-amber-700">{state.catalogProblem}</p>}
      <p className="text-xs text-zinc-500">
        SignNow invites in {state.invites.year}: {state.invites.used} of {state.invites.blockAt}.
        {state.invites.warning && ' Close to the yearly limit.'}
      </p>
      <div className="flex flex-col gap-2 border-t border-zinc-200 pt-3">
        <p className="text-sm text-zinc-600">
          Test agreement on a made-up student. No lead is touched and nothing is sent to anyone. Open the link to check the
          filled fields, then delete it.
        </p>
        {!trial?.documentId && state.courses.length > 0 && (
          <label className="min-w-0 text-sm">
            <span className="mb-1 block text-zinc-600">Course for Schedule A</span>
            <select name="trial-course" value={course || state.courses[0].slug} onChange={(e) => setCourse(e.target.value)}
              className="w-full min-w-0 rounded border border-zinc-300 bg-white px-2 py-2 text-base sm:py-1.5 sm:text-sm">
              {state.courses.map((c) => <option key={c.slug} value={c.slug}>{c.name}</option>)}
            </select>
          </label>
        )}
        {trial?.signingLink && (
          <a href={trial.signingLink} target="_blank" rel="noreferrer" className="break-all text-sm underline">{trial.signingLink}</a>
        )}
        {trial?.report && <p className="break-all text-xs text-zinc-500">{trial.report}</p>}
        <div className="flex flex-col gap-2 sm:flex-row">
          {!trial?.documentId && (
            <button type="button" className={SECONDARY} disabled={busy !== null || state.catalogProblem !== null}
              onClick={() => run('trial', () => api.createSignNowTrial(course), 'Test agreement created.')}>
              {busy === 'trial' && <Spinner className="h-4 w-4" />}Create test agreement
            </button>
          )}
          {trial?.documentId && (
            <button type="button" className={SECONDARY} disabled={busy !== null}
              onClick={() => run('check', api.checkSignNowTrial, 'Test agreement checked.')}>
              {busy === 'check' && <Spinner className="h-4 w-4" />}Check again
            </button>
          )}
          {trial && (
            <button type="button" className={SECONDARY} disabled={busy !== null}
              onClick={() => run('delete', api.deleteSignNowTrial, 'Test agreement deleted.')}>
              {busy === 'delete' && <Spinner className="h-4 w-4" />}Delete test agreement
            </button>
          )}
        </div>
      </div>

      {error && <p role="alert" className="break-words text-sm text-red-600">{error}</p>}
      {done && <p role="status" className="text-sm text-green-700">{done}</p>}
    </section>
  );
}
