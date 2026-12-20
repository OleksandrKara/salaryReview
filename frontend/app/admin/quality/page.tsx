import { serverApi } from '../../lib/serverApi';
import { t } from '../../lib/i18n';
import PageHeader from '../../components/PageHeader';
import QualityRegisterView from './QualityRegisterView';

// Owner/manager: free fixes and redos, how they are attributed to masters, and what is still missing.
export default async function QualityPage() {
  const me = await serverApi.getMe();
  const lang = me.preferredLanguage;
  const register = await serverApi.getQualityRegister(90);

  return (
    <main className="mx-auto max-w-5xl p-4 sm:p-8">
      <PageHeader title={t(lang, 'qTitle')} role={me.role} language={lang} activeBusinessId={me.activeBusinessId} businesses={me.businesses} />
      <p className="mb-6 max-w-3xl text-sm text-zinc-600">{t(lang, 'qIntro')}</p>
      <QualityRegisterView register={register} language={lang} />
    </main>
  );
}
