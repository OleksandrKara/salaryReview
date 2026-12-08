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
  // Everything is asked for at once. The division wanted (link or cookie) is sent along: the backend ignores it for a business
  // with one division, and the divisions answer says whether it means anything; if not, the rest is asked again without it.
  // The table's comparison with the previous period is loaded by the browser after the first paint.
  const wanted = (urlParams.division ?? jar.get(PPC_DIVISION_COOKIE)?.value ?? '').toUpperCase();
  const slice = /^[A-Z_]{1,32}$/.test(wanted) && wanted !== 'ALL' ? wanted : undefined;
  const rest = (division?: string) => Promise.all([
    serverApi.getGooglePpc(bounds.from, bounds.to, division).catch(() => null),
    serverApi.getGooglePpcLeads(bounds.from, bounds.to, division).catch(() => []),
    serverApi.getGooglePpcMoney(bounds.from, bounds.to, division).catch(() => null),
  ]);
  const [report, margins, first] = await Promise.all([
    serverApi.getGooglePpcDivisions(bounds.from, bounds.to, false).catch(() => null),
    serverApi.getMargins(),
    rest(slice),
  ]);
  const division = report && report.divisions.length > 1 && report.divisions.some((d) => d.key === wanted) ? wanted : null;
  const [data, leads, money] = division === (slice ?? null) ? first : await rest(division ?? undefined);

  return (
    <main className="mx-auto w-full min-w-0 max-w-6xl p-4 sm:p-8">
      <PageHeader title="Google PPC" role={me.role} language={me.preferredLanguage} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
      <MarketingTabs />
      <GooglePpcView initialSelection={selection} initialData={data} initialLeads={leads} initialMoney={money} initialMargins={margins} initialReport={report} initialDivision={division} timeZone={timeZone} isOwner={me.role === 'OWNER'} />
    </main>
  );
}
