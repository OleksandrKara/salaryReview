import { redirect } from 'next/navigation';
import { serverApi } from '../../../lib/serverApi';
import PageHeader from '../../../components/PageHeader';
import StripeSettingsForm from './StripeSettingsForm';
import StripeHistory from './StripeHistory';
import StripeWebhook from './StripeWebhook';
import StripeReminder from './StripeReminder';
import BalanceReminder from './BalanceReminder';

// Owner-only. Connects this business's Stripe account for Academy payments. Keys are encrypted at rest
// and never shown again, only their last 4 characters.
export default async function StripeSettingsPage() {
  const me = await serverApi.getMe();
  if (me.role !== 'OWNER') redirect('/reports');
  const settings = await serverApi.getStripeSettings();

  return (
    <main className="mx-auto max-w-2xl px-4 py-10">
      <PageHeader title="Stripe" role={me.role} language={me.preferredLanguage} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
      <p className="mt-1 text-sm text-zinc-500">
        Connects Stripe for Academy payments. Keys are encrypted at rest and never shown again. The test key is for
        trying things with fake cards; nothing real is charged or sent in test mode.
      </p>
      <StripeSettingsForm initialSettings={settings} />
      <StripeWebhook />
      <StripeReminder />
      <BalanceReminder />
      <StripeHistory />
    </main>
  );
}
