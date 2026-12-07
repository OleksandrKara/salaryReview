import { redirect } from 'next/navigation';
import { serverApi } from '../../../lib/serverApi';
import PageHeader from '../../../components/PageHeader';
import AgreementTemplateCard from './AgreementTemplateCard';
import UnsignedReminderCard from './UnsignedReminderCard';
import SignNowSettingsForm from './SignNowSettingsForm';

// Owner-only. Connects this business's SignNow account for Academy student agreements. Secrets are
// encrypted at rest; the SignNow password is used once to get a token and is never stored.
export default async function SignNowSettingsPage() {
  const me = await serverApi.getMe();
  if (me.role !== 'OWNER') redirect('/reports');
  const [settings, agreement, reminder] = await Promise.all([serverApi.getSignNowSettings(), serverApi.getSignNowAgreementSettings(), serverApi.getAgreementReminder()]);

  return (
    <main className="mx-auto max-w-2xl px-4 py-10">
      <PageHeader title="SignNow" role={me.role} language={me.preferredLanguage} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
      <p className="mt-1 text-sm text-zinc-500">
        Connects SignNow for Academy enrollment agreements. The Client Secret is encrypted at rest
        and never shown again. Email and password are used once to sign in and are not stored.
      </p>
      <SignNowSettingsForm initialSettings={settings} />
      {settings.connected && <AgreementTemplateCard initial={agreement} />}
      {settings.connected && <UnsignedReminderCard initial={reminder} />}
    </main>
  );
}
