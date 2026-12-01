'use client';

import { useState } from 'react';
import { api } from '../../../lib/api';
import { Spinner } from '../../../components/Spinner';
import type { SignNowEnvironment, SignNowSettingsDto, SignNowTestResult } from '../../../lib/types';

const ENVIRONMENTS: { key: SignNowEnvironment; label: string }[] = [
  { key: 'SANDBOX', label: 'Development' },
  { key: 'PRODUCTION', label: 'Live' },
];

// text-base on phones keeps iOS from zooming into the field on focus.
const INPUT = 'w-full rounded border border-zinc-300 px-2 py-2 text-base sm:py-1.5 sm:text-sm';

function keepHint(set: boolean, masked: string | null) {
  return set ? `Saved ${masked}. Blank keeps it` : 'Not set';
}

export default function SignNowSettingsForm({ initialSettings }: { initialSettings: SignNowSettingsDto }) {
  const [settings, setSettings] = useState(initialSettings);
  const [environment, setEnvironment] = useState<SignNowEnvironment>(initialSettings.environment);
  // Secret fields always start blank: GET returns masks only, and a blank field keeps the value.
  const [clientId, setClientId] = useState('');
  const [clientSecret, setClientSecret] = useState('');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState<'save' | 'test' | null>(null);
  const [saved, setSaved] = useState(false);
  const [error, setError] = useState('');
  const [result, setResult] = useState<SignNowTestResult | null>(null);

  const environmentChanged = environment !== settings.environment;
  const unsaved = environmentChanged || [clientId, clientSecret, email, password].some((v) => v !== '');
  const status = settings.connected
    ? `Connected, ${settings.environment === 'SANDBOX' ? 'development' : 'live'}`
    : 'Not connected';

  async function save(e: React.FormEvent) {
    e.preventDefault();
    setBusy('save');
    setSaved(false);
    setError('');
    setResult(null);
    try {
      const updated = await api.updateSignNowSettings({
        environment,
        clientId: clientId || undefined,
        clientSecret: clientSecret || undefined,
        email: email || undefined,
        password: password || undefined,
      });
      setSettings(updated);
      setClientId('');
      setClientSecret('');
      setEmail('');
      setPassword('');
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
      const outcome = await api.testSignNowConnection();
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
        <span
          className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium ${
            settings.connected ? 'bg-green-50 text-green-800' : 'bg-zinc-100 text-zinc-600'
          }`}
        >
          <span className={`h-1.5 w-1.5 rounded-full ${settings.connected ? 'bg-green-600' : 'bg-zinc-400'}`} aria-hidden />
          {status}
        </span>
        {settings.connected && settings.accountEmail && (
          <span className="break-all text-xs text-zinc-500">{settings.accountEmail}</span>
        )}
      </div>

      <fieldset className="text-sm">
        <legend className="mb-1 text-zinc-600">Environment</legend>
        <div className="grid grid-cols-2 gap-1 rounded-lg bg-zinc-100 p-1 sm:w-64">
          {ENVIRONMENTS.map((option) => (
            <label
              key={option.key}
              className={`cursor-pointer rounded-md px-3 py-2 text-center font-medium focus-within:ring-2 focus-within:ring-zinc-900 sm:py-1.5 ${
                environment === option.key ? 'bg-white text-zinc-900 shadow-sm' : 'text-zinc-500'
              }`}
            >
              <input
                type="radio"
                name="signnow-environment"
                value={option.key}
                checked={environment === option.key}
                onChange={() => setEnvironment(option.key)}
                className="sr-only"
              />
              {option.label}
            </label>
          ))}
        </div>
      </fieldset>

      {environment === 'SANDBOX' && (
        <p className="text-sm text-zinc-600">
          Development means your SignNow app has not been switched to Live in the SignNow API dashboard. It uses
          the same SignNow server and the same keys. Documents signed in this mode are not legally binding.
        </p>
      )}
      {environment === 'PRODUCTION' && (
        <p role="alert" className="rounded border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900">
          Live mode uses your real SignNow account. Documents are legally binding and invites count
          against your plan.
        </p>
      )}
      {environmentChanged && settings.clientIdSet && (
        <p className="text-sm text-amber-700">
          Saving a different environment disconnects the current one. Enter the Client ID and Client
          Secret for this environment, plus email and password.
        </p>
      )}

      <label className="text-sm">
        <span className="mb-1 block text-zinc-600">Client ID</span>
        <input
          name="signnow-client-id"
          value={clientId}
          onChange={(e) => setClientId(e.target.value)}
          placeholder={keepHint(settings.clientIdSet, settings.clientIdMasked)}
          autoComplete="off"
          autoCapitalize="none"
          spellCheck={false}
          className={INPUT}
        />
      </label>

      <label className="text-sm">
        <span className="mb-1 block text-zinc-600">Client Secret</span>
        <input
          type="password"
          name="signnow-client-secret"
          value={clientSecret}
          onChange={(e) => setClientSecret(e.target.value)}
          placeholder={keepHint(settings.clientSecretSet, settings.clientSecretMasked)}
          autoComplete="new-password"
          className={INPUT}
        />
      </label>

      <div className="grid gap-4 sm:grid-cols-2">
        <label className="text-sm">
          <span className="mb-1 block text-zinc-600">SignNow email</span>
          <input
            type="email"
            name="signnow-email"
            value={email}
            onChange={(e) => setEmail(e.target.value)}
            placeholder={settings.connected ? 'Only to reconnect' : 'Account email'}
            autoComplete="off"
            className={INPUT}
          />
        </label>
        <label className="text-sm">
          <span className="mb-1 block text-zinc-600">SignNow password</span>
          <input
            type="password"
            name="signnow-password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            placeholder={settings.connected ? 'Only to reconnect' : 'Account password'}
            autoComplete="new-password"
            className={INPUT}
          />
        </label>
      </div>

      {error && <p role="alert" className="text-sm text-red-600">{error}</p>}

      <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:gap-3">
        <button
          type="submit"
          disabled={busy !== null}
          className="inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2 text-sm font-medium text-white disabled:opacity-50"
        >
          {busy === 'save' && <Spinner className="h-4 w-4" />}
          {busy === 'save' ? 'Saving…' : 'Save'}
        </button>
        <button
          type="button"
          onClick={test}
          disabled={busy !== null || !settings.connected || unsaved}
          className="inline-flex items-center justify-center gap-2 rounded border border-zinc-300 px-4 py-2 text-sm font-medium text-zinc-800 disabled:opacity-50"
        >
          {busy === 'test' && <Spinner className="h-4 w-4" />}
          {busy === 'test' ? 'Checking…' : 'Test connection'}
        </button>
        {saved && (
          <span role="status" className="text-sm text-green-700">
            {settings.connected ? 'Saved.' : 'Saved. Enter email and password to connect.'}
          </span>
        )}
      </div>
      {settings.connected && unsaved && (
        <p className="text-xs text-zinc-500">Save your changes before testing the connection.</p>
      )}

      {result && (
        <div
          role="status"
          className={`rounded border p-3 text-sm ${
            result.ok ? 'border-green-200 bg-green-50 text-green-900' : 'border-red-200 bg-red-50 text-red-800'
          }`}
        >
          <p className="break-words font-medium">{result.message}</p>
          {result.ok && result.accountEmail && <p className="mt-1 break-all">Account: {result.accountEmail}</p>}
          {result.templateNames.length > 0 && (
            <ul className="mt-2 max-h-60 list-disc overflow-y-auto pl-5">
              {result.templateNames.map((name, i) => (
                <li key={`${i}-${name}`} className="break-words">{name}</li>
              ))}
            </ul>
          )}
        </div>
      )}

      <div className="text-xs text-zinc-400">
        <p>
          Last checked {settings.lastCheckedAt ? new Date(settings.lastCheckedAt).toLocaleString() : 'never'}.
        </p>
        {settings.lastError && !result && (
          <p className="mt-1 break-words text-amber-600">Last check error: {settings.lastError}</p>
        )}
      </div>
    </form>
  );
}
