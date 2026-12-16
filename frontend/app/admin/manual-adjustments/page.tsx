import { serverApi } from '../../lib/serverApi';
import PageHeader from '../../components/PageHeader';
import ManualAdjustmentManager from './ManualAdjustmentManager';

// Owner: full access. Manager: read-only (recording/removing an adjustment is an owner-only payroll
// decision; managers just need visibility into what's been adjusted) — a deliberate exception for
// money Square can't reflect on its own: a credit for a service recorded too messily to
// auto-attribute (e.g. a card-machine payment with no service line, or the wrong date), or a
// deduction for something like a refunded service.
export default async function ManualAdjustmentsPage() {
  const [me, adjustments, providers, settings] = await Promise.all([
    serverApi.getMe(),
    serverApi.listManualAdjustments(),
    serverApi.listProviders(),
    // Only the owner can read business settings; the rate and cutoff just make the form's estimate more exact.
    serverApi.getBusinessSettings().catch(() => null),
  ]);
  const canEdit = me.role === 'OWNER';

  return (
    <main className="mx-auto max-w-4xl p-4 sm:p-8">
      <PageHeader title="Credits and deductions" />
      <p className="mb-6 max-w-3xl text-sm text-zinc-600">
        Fix a provider&apos;s pay for money Square can&apos;t show on its own. Pick what happened: a{' '}
        <span className="font-medium">credit</span> for a service Square missed, a{' '}
        <span className="font-medium">deduction</span> for a refunded service, or a{' '}
        <span className="font-medium">flat amount</span> to add to or take from the pay exactly as typed. Nothing here
        touches Square or charges a customer.
      </p>
      <ManualAdjustmentManager initialAdjustments={adjustments} providers={providers.filter((p) => p.active)} canEdit={canEdit}
        baseRate={settings?.baseCommissionRate ?? null} priceCutoff={settings?.servicePriceCutoff ?? null} />
    </main>
  );
}
