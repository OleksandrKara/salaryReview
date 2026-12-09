import { redirect } from 'next/navigation';
import { serverApi } from '../../../lib/serverApi';
import PageHeader from '../../../components/PageHeader';
import EmailSettingsForm from './EmailSettingsForm';

// Owner-only. The business mailbox that Messages sends from and reads replies in. Secrets are encrypted and never shown.
export default async function EmailSettingsPage() {
  const me = await serverApi.getMe();
  if (me.role !== 'OWNER') redirect('/reports');
  const settings = await serverApi.getEmailSettings();

  return (
    <main className="mx-auto max-w-2xl px-4 py-10">
      <PageHeader title="Email" role={me.role} language={me.preferredLanguage} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
      <p className="mt-1 text-sm text-zinc-500">
        The business mailbox used by Messages: emails to clients go out from this address and their replies come back
        into the same conversation. Passwords and keys are encrypted and never shown again.
      </p>
      <EmailSettingsForm initialSettings={settings} />
    </main>
  );
}
