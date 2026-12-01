'use client';

import { useState } from 'react';
import { api } from '../../../lib/api';
import { Spinner } from '../../../components/Spinner';
import type { SignNowAgreementSettings } from '../../../lib/types';

const PRIMARY = 'inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2 text-sm font-medium text-white disabled:opacity-50';
const SECONDARY = 'inline-flex items-center justify-center gap-2 rounded border border-zinc-300 px-4 py-2 text-sm font-medium text-zinc-800 disabled:opacity-50';

export default function AgreementTemplateCard({ initial }: { initial: SignNowAgreementSettings }) {
  const [state, setState] = useState(initial);
  const [busy, setBusy] = useState<'template' | 'trial' | 'check' | 'delete' | null>(null);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');

  async function run(kind: 'template' | 'trial' | 'check' | 'delete', call: () => Promise<SignNowAgreementSettings>, message: string) {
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
  const status = !state.templateCreated ? 'No template yet' : state.templateCurrent ? 'Template is up to date' : 'The agreement text changed: update the template';

  return (
    <section className="mt-4 flex min-w-0 flex-col gap-3 rounded-lg p-4 ring-1 ring-zinc-200">
      <h2 className="text-sm font-semibold text-zinc-900">Enrollment agreement</h2>
      <p className={`text-sm ${state.templateCurrent ? 'text-green-700' : 'text-amber-700'}`}>
        {status}
        {state.templateCreatedAt && <span className="text-zinc-500"> · created {new Date(state.templateCreatedAt).toLocaleString()}</span>}
      </p>
      <p className="text-xs text-zinc-500">
        SignNow invites in {state.invites.year}: {state.invites.used} of {state.invites.blockAt}.
        {state.invites.warning && ' Close to the yearly limit.'}
      </p>
      <button type="button" className={`${PRIMARY} sm:self-start`} disabled={busy !== null}
        onClick={() => run('template', api.createSignNowTemplate, 'Template saved in SignNow.')}>
        {busy === 'template' && <Spinner className="h-4 w-4" />}
        {state.templateCreated ? 'Update template' : 'Create template'}
      </button>

      <div className="flex flex-col gap-2 border-t border-zinc-200 pt-3">
        <p className="text-sm text-zinc-600">
          Test agreement on a made-up student. No lead is touched and nothing is sent to anyone. Open the link to check the
          filled fields, then delete it.
        </p>
        {trial?.signingLink && (
          <a href={trial.signingLink} target="_blank" rel="noreferrer" className="break-all text-sm underline">{trial.signingLink}</a>
        )}
        {trial?.report && <p className="break-all text-xs text-zinc-500">{trial.report}</p>}
        <div className="flex flex-col gap-2 sm:flex-row">
          {!trial?.documentId && (
            <button type="button" className={SECONDARY} disabled={busy !== null || !state.templateCurrent}
              onClick={() => run('trial', api.createSignNowTrial, 'Test agreement created.')}>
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
