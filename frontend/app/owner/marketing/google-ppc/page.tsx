import { cookies } from 'next/headers';
import { redirect } from 'next/navigation';
import { serverApi } from '../../../lib/serverApi';
import PageHeader from '../../../components/PageHeader';
import MarketingTabs from '../MarketingTabs';
import { cookieToParams, parsePeriodParams, periodToBounds, PPC_PERIOD_COOKIE } from '../period';
import GooglePpcView from './GooglePpcView';
import { PPC_DIVISION_COOKIE } from './divisionCookie';

export default async function GooglePpcPage({
  searchParams,
}: {
  searchParams: Promise<{ period?: string; from?: string; to?: string; division?: string }>;
}) {
  const urlParams = await searchParams;
  // An explicit ?period= in the link wins; otherwise the period chosen last time on this tab is restored.
  const jar = await cookies();
  const params = urlParams.period ? urlParams : (cookieToParams(jar.get(PPC_PERIOD_COOKIE)?.value) ?? urlParams);
  const [me, businessSettings] = await Promise.all([
    serverApi.getMe(),
    serverApi.getBusinessSettings().catch(() => null),
  ]);
  if (me?.role !== 'OWNER' && me?.role !== 'ADS_MANAGER') redirect('/reports');
  const timeZone = businessSettings?.timezone;
  const selection = parsePeriodParams(params);
  const bounds = periodToBounds(selection, timeZone);
  // The divisions come first: they say whether ?division= (or the remembered one) means anything for this business.
  const report = await serverApi.getGooglePpcDivisions(bounds.from, bounds.to).catch(() => null);
  const wanted = (urlParams.division ?? jar.get(PPC_DIVISION_COOKIE)?.value ?? '').toUpperCase();
  const division = report && report.divisions.length > 1 && report.divisions.some((d) => d.key === wanted) ? wanted : null;
  const [data, leads, money, margins] = await Promise.all([
    serverApi.getGooglePpc(bounds.from, bounds.to, division ?? undefined).catch(() => null),
    serverApi.getGooglePpcLeads(bounds.from, bounds.to, division ?? undefined).catch(() => []),
    serverApi.getGooglePpcMoney(bounds.from, bounds.to, division ?? undefined).catch(() => null),
    serverApi.getMargins(),
  ]);

  return (
    <main className="mx-auto w-full min-w-0 max-w-6xl p-4 sm:p-8">
      <PageHeader title="Google PPC" role={me.role} language={me.preferredLanguage} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
      <MarketingTabs />
      <GooglePpcView initialSelection={selection} initialData={data} initialLeads={leads} initialMoney={money} initialMargins={margins} initialReport={report} initialDivision={division} timeZone={timeZone} isOwner={me.role === 'OWNER'} />
    </main>
  );
}
