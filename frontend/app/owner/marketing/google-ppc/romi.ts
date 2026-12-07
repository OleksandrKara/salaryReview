import type { Margins } from '../../../lib/types';

/**
 * Rough profit after the costs we can name: the master's share and the card fee come off revenue,
 * and materials are charged once per customer who paid a deposit (a procedure was booked).
 * The agency's monthly fee is spread over the days of the period (a month is 30.4375 days).
 * Rent, insurance and other overhead are not included.
 */
export const DAYS_PER_MONTH = 365.25 / 12;

export function profitAfterCosts(revenue: number, procedures: number, m: Margins, periodDays = 0): number {
  const share = (m.masterPct + m.squarePct) / 100;
  const agency = (m.agencyMonthly ?? 0) * (periodDays / DAYS_PER_MONTH);
  return revenue * (1 - share) - m.materialPerProcedure * procedures - agency;
}

/** Return on marketing investment in percent, or null when nothing was spent. */
export function romiPercent(revenue: number, spend: number, procedures: number, m: Margins, periodDays = 0): number | null {
  if (spend <= 0) return null;
  return ((profitAfterCosts(revenue, procedures, m, periodDays) - spend) / spend) * 100;
}
