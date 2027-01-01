'use client';

import { useEffect, useState } from 'react';
import type { Language } from '../../../lib/types';
import { t } from '../../../lib/i18n';
import { type PayTerms, tcFetch, usd } from '../../../lib/timecards';

const field = 'rounded border border-zinc-300 px-2 py-1 text-sm';

const pct = (v: number | null) => (v == null ? '' : String(Math.round(v * 10000) / 100));
const dollars = (c: number | null) => (c == null ? '' : (c / 100).toFixed(2));

/** Owner-only: the pay terms of a W2 employee who is paid a percentage of revenue. Saving starts new terms on the chosen date. */
export default function PayTermsPanel({ providerId, defaultDowntimeCents, lang }: { providerId: number; defaultDowntimeCents: number | null; lang: Language }) {
  const [terms, setTerms] = useState<PayTerms | null>(null);
  const [percent, setPercent] = useState('42');
  const [downtime, setDowntime] = useState(dollars(defaultDowntimeCents ?? 1850));
  const [threshold, setThreshold] = useState('30');
  const [bonus, setBonus] = useState('10.00');
  const [guarantee, setGuarantee] = useState('');
  const [basis, setBasis] = useState<'GROSS' | 'NET'>('GROSS');
  const [from, setFrom] = useState(new Date().toISOString().slice(0, 10));
  const [msg, setMsg] = useState('');
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    tcFetch<PayTerms>(`admin/providers/${providerId}/pay-terms`)
      .then((x) => {
        setTerms(x);
        if (x.set) {
          setPercent(pct(x.percent));
          setDowntime(dollars(x.downtimeRateCents));
          setThreshold(String(x.bonusThreshold ?? 30));
          setBonus(dollars(x.bonusCents));
          setGuarantee(pct(x.guaranteePercent));
          setBasis(x.revenueBasis);
          setFrom(x.effectiveFrom ?? from);
        }
      })
      .catch((e: Error) => setMsg(e.message));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [providerId]);

  const save = async () => {
    setBusy(true);
    setMsg('');
    try {
      const saved = await tcFetch<PayTerms>(`admin/providers/${providerId}/pay-terms`, 'PUT', {
        percent: Number(percent) / 100,
        downtimeRateCents: Math.round(Number(downtime) * 100),
        bonusThreshold: Number(threshold),
        bonusCents: Math.round(Number(bonus) * 100),
        guaranteePercent: guarantee.trim() === '' ? null : Number(guarantee) / 100,
        revenueBasis: basis,
        effectiveFrom: from,
      });
      setTerms(saved);
      setMsg(t(lang, 'tcTermsSaved'));
    } catch (e) {
      setMsg((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <fieldset className="mt-3 rounded border border-zinc-200 p-3 text-sm">
      <legend className="px-1 text-zinc-600">{t(lang, 'tcTermsTitle')}</legend>
      {terms && !terms.set && <p className="mb-2 text-amber-800">{t(lang, 'tcTermsNone')}</p>}
      <div className="grid gap-3 sm:grid-cols-2">
        <label className="flex flex-col gap-1">{t(lang, 'tcTermsPercent')}
          <input className={field} inputMode="decimal" value={percent} onChange={(e) => setPercent(e.target.value)} />
        </label>
        <label className="flex flex-col gap-1">{t(lang, 'tcTermsDowntime')}
          <input className={field} inputMode="decimal" value={downtime} onChange={(e) => setDowntime(e.target.value)} />
        </label>
        <label className="flex flex-col gap-1">{t(lang, 'tcTermsThreshold')}
          <input className={field} inputMode="numeric" value={threshold} onChange={(e) => setThreshold(e.target.value)} />
        </label>
        <label className="flex flex-col gap-1">{t(lang, 'tcTermsBonus')}
          <input className={field} inputMode="decimal" value={bonus} onChange={(e) => setBonus(e.target.value)} />
        </label>
        <label className="flex flex-col gap-1">{t(lang, 'tcTermsGuarantee')}
          <input className={field} inputMode="decimal" value={guarantee} onChange={(e) => setGuarantee(e.target.value)} />
        </label>
        <label className="flex flex-col gap-1">{t(lang, 'tcTermsBasis')}
          <select className={field} value={basis} onChange={(e) => setBasis(e.target.value as 'GROSS' | 'NET')}>
            <option value="GROSS">{t(lang, 'tcTermsGross')}</option>
            <option value="NET">{t(lang, 'tcTermsNet')}</option>
          </select>
        </label>
        <label className="flex flex-col gap-1">{t(lang, 'tcTermsFrom')}
          <input className={field} type="date" value={from} onChange={(e) => setFrom(e.target.value)} />
        </label>
        {terms && <div className="flex flex-col justify-end text-xs text-zinc-500">{t(lang, 'tcTermsMinWage')}: {usd(terms.minimumWageCents)}</div>}
      </div>
      <div className="mt-3 flex items-center gap-3">
        <button type="button" disabled={busy} onClick={save} className="rounded bg-zinc-900 px-3 py-1.5 text-sm text-white disabled:opacity-50">{t(lang, 'tcTermsSave')}</button>
        {msg && <span className="text-sm text-zinc-600">{msg}</span>}
      </div>
    </fieldset>
  );
}
