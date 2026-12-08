'use client';

import { useState } from 'react';
import { api } from '../../../lib/api';
import { Spinner } from '../../../components/Spinner';
import type { StripeMode, StripeSettings, StripeTestResult } from '../../../lib/types';

const MODES: { key: StripeMode; label: string }[] = [
  { key: 'TEST', label: 'Test' },
  { key: 'LIVE', label: 'Live' },
];

// text-base on phones keeps iOS from zooming into the field on focus.
const INPUT = 'w-full rounded border border-zinc-300 px-2 py-2 font-mono text-base sm:py-1.5 sm:text-sm';

function hint(masked: string | null) {
  return masked ? `Saved ${masked}. Leave blank to keep it` : 'Not saved yet';
}

export default function StripeSettingsForm({ initialSettings }: { initialSettings: StripeSettings }) {
  const [settings, setSettings] = useState(initialSettings);
  const [mode, setMode] = useState<StripeMode>(initialSettings.activeMode);
  // Key fields always start blank: GET returns masks only, and a blank field keeps the value.
  const [testKey, setTestKey] = useState('');
  const [liveKey, setLiveKey] = useState('');
  const [busy, setBusy] = useState<'save' | 'test' | null>(null);
  const [saved, setSaved] = useState(false);
  const [error, setError] = useState('');
  const [result, setResult] = useState<StripeTestResult | null>(null);

  const unsaved = mode !== settings.activeMode || testKey !== '' || liveKey !== '';
  const connected = settings.checkedMode === settings.activeMode && settings.lastError === null && settings.lastCheckedAt !== null;

  async function save(e: React.FormEvent) {
    e.preventDefault();
    setBusy('save');
    setSaved(false);
    setError('');
    setResult(null);
    try {
      const updated = await api.updateStripeSettings({ activeMode: mode, testKey: testKey || undefined, liveKey: liveKey || undefined });
      setSettings(updated);
      setTestKey('');
      setLiveKey('');
      setSaved(true);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to save');
    } finally {
      setBusy(null);
    }
  }

  async function test() {
    setBusy('test');
    setSaved(false);
    setError('');
    setResult(null);
    try {
      const outcome = await api.testStripeConnection();
      setResult(outcome);
      setSettings(outcome.settings);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to test the connection');
    } finally {
      setBusy(null);
    }
  }

  return (
    <form onSubmit={save} className="mt-6 flex flex-col gap-4 rounded-lg p-4 ring-1 ring-zinc-200">
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
        <span className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium ${connected ? 'bg-green-50 text-green-800' : 'bg-zinc-100 text-zinc-600'}`}>
          <span className={`h-1.5 w-1.5 rounded-full ${connected ? 'bg-green-600' : 'bg-zinc-400'}`} aria-hidden />
          {connected ? `Connected, ${settings.activeMode === 'TEST' ? 'test mode' : 'live mode'}` : 'Not checked'}
        </span>
        {connected && settings.accountName && <span className="break-all text-xs text-zinc-500">{settings.accountName}</span>}
      </div>

      <fieldset className="text-sm">
        <legend className="mb-1 text-zinc-600">Mode in use</legend>
        <div className="grid grid-cols-2 gap-1 rounded-lg bg-zinc-100 p-1 sm:w-64">
          {MODES.map((option) => (
            <label key={option.key} className={`cursor-pointer rounded-md px-3 py-2 text-center font-medium focus-within:ring-2 focus-within:ring-zinc-900 sm:py-1.5 ${mode === option.key ? 'bg-white text-zinc-900 shadow-sm' : 'text-zinc-500'}`}>
              <input type="radio" name="stripe-mode" value={option.key} checked={mode === option.key} onChange={() => setMode(option.key)} className="sr-only" />
              {option.label}
            </label>
          ))}
        </div>
      </fieldset>
      {mode === 'LIVE' && (
        <p role="alert" className="rounded border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900">
          Live mode uses your real Stripe account: invoices go to real students and real money moves.
        </p>
      )}

      <label className="block text-sm text-zinc-700" htmlFor="stripe-test-key">
        Test key (starts with rk_test_)
        <input id="stripe-test-key" className={`${INPUT} mt-1`} value={testKey} autoComplete="off" spellCheck={false}
          placeholder={hint(settings.testKeyMasked)} onChange={(e) => setTestKey(e.target.value)} />
      </label>
      <label className="block text-sm text-zinc-700" htmlFor="stripe-live-key">
        Live key (starts with rk_live_)
        <input id="stripe-live-key" className={`${INPUT} mt-1`} value={liveKey} autoComplete="off" spellCheck={false}
          placeholder={hint(settings.liveKeyMasked)} onChange={(e) => setLiveKey(e.target.value)} />
      </label>

      {settings.liveKeyMasked && (
        <div className="flex flex-col gap-2 rounded-lg bg-zinc-50 p-3 text-sm" data-testid="live-invoices">
          <p className="font-medium text-zinc-900">Live invoices {settings.liveInvoicesEnabled ? 'are ON' : 'are OFF'}</p>
          <p className="text-zinc-600">
            {settings.liveInvoicesEnabled
              ? 'Invoices made from a lead card in Live mode are real: the student gets a Stripe email and can pay.'
              : 'While off, Live mode only reads payments. Turn on to send real invoices to students from a lead card.'}
          </p>
          <div>
            <button type="button" disabled={busy !== null}
              onClick={async () => {
                if (!settings.liveInvoicesEnabled && !window.confirm('Turn on Live invoices? Invoices from lead cards will go to real students and real money can be charged.')) return;
                setBusy('save'); setError('');
                try { setSettings(await api.setStripeLiveInvoices(!settings.liveInvoicesEnabled)); } catch (err) { setError(err instanceof Error ? err.message : 'Could not change the switch'); } finally { setBusy(null); }
              }}
              className={`inline-flex items-center justify-center gap-2 rounded px-4 py-2 text-sm font-medium disabled:opacity-40 ${settings.liveInvoicesEnabled ? 'ring-1 ring-zinc-300 text-zinc-800' : 'bg-red-700 text-white'}`}>
              {settings.liveInvoicesEnabled ? 'Turn off Live invoices' : 'Turn on Live invoices'}
            </button>
          </div>
        </div>
      )}

      {error && <p role="alert" className="break-words text-sm text-red-700">{error}</p>}
      {saved && !unsaved && <p role="status" className="text-sm text-green-700">Saved. Press Test connection to check the key.</p>}
      {settings.lastError && !result && <p role="alert" className="break-words text-sm text-amber-700">{settings.lastError}</p>}

      <div className="flex flex-col gap-2 sm:flex-row">
        <button type="submit" disabled={busy !== null || !unsaved} className="inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40 sm:py-2">
          {busy === 'save' && <Spinner className="h-4 w-4" />}Save
        </button>
        <button type="button" onClick={test} disabled={busy !== null || unsaved} className="inline-flex items-center justify-center gap-2 rounded px-4 py-2.5 text-sm ring-1 ring-zinc-300 disabled:opacity-40 sm:py-2">
          {busy === 'test' && <Spinner className="h-4 w-4" />}Test connection
        </button>
      </div>

      {result && (
        <div className="flex flex-col gap-2 rounded-lg bg-zinc-50 p-3 text-sm" data-testid="stripe-test-result">
          <p className={`break-words font-medium ${result.result.ok ? 'text-green-800' : 'text-red-700'}`}>{result.result.message}</p>
          {result.result.accountName && <p className="text-zinc-600">Account: {result.result.accountName}</p>}
          {result.result.permissions.length > 0 && (
            <ul className="grid gap-1 sm:grid-cols-2">
              {result.result.permissions.map((p) => (
                <li key={p.name} className={p.ok ? 'text-zinc-800' : 'text-amber-800'}>
                  <span aria-hidden>{p.ok ? '✓' : '✗'}</span> {p.name}{p.ok ? '' : ' (not allowed)'}
                </li>
              ))}
            </ul>
          )}
        </div>
      )}
    </form>
  );
}
