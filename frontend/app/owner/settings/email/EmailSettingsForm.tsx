'use client';

import { useState } from 'react';
import { api } from '../../../lib/api';
import { Spinner } from '../../../components/Spinner';
import type { EmailProvider, EmailSettings, EmailTestResult } from '../../../lib/types';

// text-base on phones keeps iOS from zooming into the field on focus.
const INPUT = 'mt-1 w-full min-w-0 rounded border border-zinc-300 px-2 py-2 text-base sm:py-1.5 sm:text-sm';

function formOf(s: EmailSettings) {
  return {
    provider: s.provider,
    fromAddress: s.fromAddress ?? '',
    fromName: s.fromName ?? '',
    signature: s.signature ?? '',
    smtpHost: s.smtpHost ?? 'smtp.zoho.com',
    smtpPort: String(s.smtpPort ?? 465),
    imapHost: s.imapHost ?? 'imap.zoho.com',
    imapPort: String(s.imapPort ?? 993),
    dailyLimit: String(s.dailyLimit),
    // Secrets always start blank: GET never returns them, and a blank field keeps the stored one.
    serviceAccountJson: '',
    password: '',
  };
}

export default function EmailSettingsForm({ initialSettings }: { initialSettings: EmailSettings }) {
  const [settings, setSettings] = useState(initialSettings);
  const [form, setForm] = useState(() => formOf(initialSettings));
  const [busy, setBusy] = useState<'save' | 'test' | 'switch' | null>(null);
  const [error, setError] = useState('');
  const [saved, setSaved] = useState(false);
  const [result, setResult] = useState<EmailTestResult['result'] | null>(null);

  const unsaved = JSON.stringify(form) !== JSON.stringify(formOf(settings));
  const set = (key: keyof ReturnType<typeof formOf>) => (e: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) =>
    setForm((f) => ({ ...f, [key]: e.target.value }));

  async function run(kind: 'save' | 'test' | 'switch', work: () => Promise<void>) {
    setBusy(kind);
    setError('');
    setSaved(false);
    setResult(null);
    try {
      await work();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Something went wrong');
    } finally {
      setBusy(null);
    }
  }

  function save(e: React.FormEvent) {
    e.preventDefault();
    void run('save', async () => {
      const gmail = form.provider === 'GMAIL';
      const updated = await api.updateEmailSettings({
        provider: form.provider,
        fromAddress: form.fromAddress,
        fromName: form.fromName,
        signature: form.signature,
        dailyLimit: Number(form.dailyLimit),
        ...(gmail
          ? { serviceAccountJson: form.serviceAccountJson || undefined }
          : {
              password: form.password || undefined,
              smtpHost: form.smtpHost,
              smtpPort: Number(form.smtpPort),
              imapHost: form.imapHost,
              imapPort: Number(form.imapPort),
            }),
      });
      setSettings(updated);
      setForm(formOf(updated));
      setSaved(true);
    });
  }

  function toggle() {
    if (!settings.sendingEnabled && !window.confirm(`Turn on email sending? Staff will be able to email clients from ${settings.fromAddress}.`)) return;
    void run('switch', async () => {
      setSettings(await api.updateEmailSettings({ sendingEnabled: !settings.sendingEnabled }));
    });
  }

  return (
    <>
      <div className="mt-6 flex flex-col gap-2 rounded-lg bg-zinc-50 p-4 text-sm" data-testid="email-sending-switch">
        <p className="font-medium text-zinc-900">Email sending is {settings.sendingEnabled ? 'ON' : 'OFF'}</p>
        <p className="text-zinc-600">
          {settings.sendingEnabled
            ? 'Messages shows a Text | Email switch for clients with an email address.'
            : 'While off, nobody can send email from Messages.'}
        </p>
        <div>
          <button type="button" onClick={toggle} disabled={busy !== null}
            className={`inline-flex min-h-10 items-center justify-center gap-2 rounded px-4 py-2 text-sm font-medium disabled:opacity-40 ${settings.sendingEnabled ? 'text-zinc-800 ring-1 ring-zinc-300' : 'bg-zinc-900 text-white'}`}>
            {busy === 'switch' && <Spinner className="h-4 w-4" />}
            {settings.sendingEnabled ? 'Turn off email sending' : 'Turn on email sending'}
          </button>
        </div>
      </div>

      <form onSubmit={save} className="mt-4 flex flex-col gap-4 rounded-lg p-4 ring-1 ring-zinc-200">
        <fieldset className="text-sm">
          <legend className="mb-1 text-zinc-600">Mail service</legend>
          <div className="grid grid-cols-2 gap-1 rounded-lg bg-zinc-100 p-1">
            {([['GMAIL', 'Google Workspace'], ['SMTP', 'Zoho / SMTP']] as [EmailProvider, string][]).map(([key, label]) => (
              <label key={key} className={`cursor-pointer rounded-md px-2 py-2 text-center font-medium focus-within:ring-2 focus-within:ring-zinc-900 sm:py-1.5 ${form.provider === key ? 'bg-white text-zinc-900 shadow-sm' : 'text-zinc-500'}`}>
                <input type="radio" name="email-provider" className="sr-only" checked={form.provider === key} onChange={() => setForm((f) => ({ ...f, provider: key }))} />
                {label}
              </label>
            ))}
          </div>
        </fieldset>

        <label className="block text-sm text-zinc-700">Business address
          <input type="email" className={INPUT} value={form.fromAddress} onChange={set('fromAddress')} autoComplete="off" />
        </label>
        <label className="block text-sm text-zinc-700">Sender name (the From line)
          <input className={INPUT} value={form.fromName} onChange={set('fromName')} />
        </label>
        <label className="block text-sm text-zinc-700">Signature (added under every email)
          <textarea rows={4} className={INPUT} value={form.signature} onChange={set('signature')} />
        </label>

        {form.provider === 'GMAIL' ? (
          <label className="block text-sm text-zinc-700">Service account key (paste the JSON file)
            <textarea rows={4} spellCheck={false} autoComplete="off" className={`${INPUT} font-mono`} value={form.serviceAccountJson} onChange={set('serviceAccountJson')}
              placeholder={settings.serviceAccountEmail ? `Saved: ${settings.serviceAccountEmail}. Leave blank to keep it` : 'Not saved yet'} />
            {settings.serviceAccountClientId && (
              <span className="mt-1 block break-words text-xs text-zinc-500">
                Client ID for domain-wide delegation: {settings.serviceAccountClientId} (scopes gmail.send and gmail.readonly)
              </span>
            )}
          </label>
        ) : (
          <>
            <label className="block text-sm text-zinc-700">App password
              <input type="password" autoComplete="new-password" className={INPUT} value={form.password} onChange={set('password')}
                placeholder={settings.passwordSaved ? 'Saved ••••. Leave blank to keep it' : 'Not saved yet'} />
            </label>
            <div className="grid grid-cols-[1fr_6rem] gap-2">
              <label className="block text-sm text-zinc-700">Sending server (SMTP)
                <input className={INPUT} value={form.smtpHost} onChange={set('smtpHost')} />
              </label>
              <label className="block text-sm text-zinc-700">Port
                <input inputMode="numeric" className={INPUT} value={form.smtpPort} onChange={set('smtpPort')} />
              </label>
              <label className="block text-sm text-zinc-700">Receiving server (IMAP)
                <input className={INPUT} value={form.imapHost} onChange={set('imapHost')} />
              </label>
              <label className="block text-sm text-zinc-700">Port
                <input inputMode="numeric" className={INPUT} value={form.imapPort} onChange={set('imapPort')} />
              </label>
            </div>
          </>
        )}

        <label className="block text-sm text-zinc-700">Emails per person per day
          <input inputMode="numeric" className={`${INPUT} sm:w-24`} value={form.dailyLimit} onChange={set('dailyLimit')} />
        </label>

        {error && <p role="alert" className="break-words text-sm text-red-700">{error}</p>}
        {saved && !unsaved && <p role="status" className="text-sm text-green-700">Saved. Press Test connection to check it.</p>}
        {result ? (
          <div role="status" className="flex flex-col gap-1 break-words text-sm">
            <p className={result.sendOk ? 'text-green-700' : 'text-red-700'}>Sending: {result.sendMessage}</p>
            <p className={result.receiveOk ? 'text-green-700' : 'text-amber-700'}>Receiving: {result.receiveMessage}</p>
          </div>
        ) : (settings.sendError || settings.receiveError) && (
          <div className="flex flex-col gap-1 break-words text-sm text-amber-700">
            {settings.sendError && <p>Sending: {settings.sendError}</p>}
            {settings.receiveError && <p>Receiving: {settings.receiveError}</p>}
          </div>
        )}

        <div className="flex flex-col gap-2 sm:flex-row">
          <button type="submit" disabled={busy !== null || !unsaved} className="inline-flex items-center justify-center gap-2 rounded bg-zinc-900 px-4 py-2.5 text-sm font-medium text-white disabled:opacity-40 sm:py-2">
            {busy === 'save' && <Spinner className="h-4 w-4" />}Save
          </button>
          <button type="button" disabled={busy !== null || unsaved}
            onClick={() => void run('test', async () => { const r = await api.testEmailConnection(); setResult(r.result); setSettings(r.settings); })}
            className="inline-flex items-center justify-center gap-2 rounded px-4 py-2.5 text-sm ring-1 ring-zinc-300 disabled:opacity-40 sm:py-2">
            {busy === 'test' && <Spinner className="h-4 w-4" />}Test connection
          </button>
        </div>
        <p className="text-xs text-zinc-500">Test connection signs in to the mail server. It sends nothing.</p>
      </form>
    </>
  );
}
