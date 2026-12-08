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

/** Every number behind the ROMI card, in the order a person would work it out by hand. */
export interface RomiBreakdown {
  collected: number; left: number; revenue: number;
  masterPct: number; master: number; squarePct: number; square: number;
  procedures: number; materialPerProcedure: number; materials: number;
  agencyMonthly: number; periodDays: number; agency: number; agencyCounted: boolean;
  profitAfterCosts: number; spend: number; net: number; romi: number | null;
}

export function romiBreakdown(collected: number, left: number, spend: number, procedures: number, m: Margins, periodDays: number): RomiBreakdown {
  const revenue = collected + left;
  const master = revenue * (m.masterPct / 100);
  const square = revenue * (m.squarePct / 100);
  const materials = m.materialPerProcedure * procedures;
  const agencyCounted = (m.agencyMonthly ?? 0) > 0 && periodDays > 0;
  const agency = agencyCounted ? m.agencyMonthly * (periodDays / DAYS_PER_MONTH) : 0;
  const profit = revenue - master - square - materials - agency;
  const net = profit - spend;
  return {
    collected, left, revenue, masterPct: m.masterPct, master, squarePct: m.squarePct, square,
    procedures, materialPerProcedure: m.materialPerProcedure, materials,
    agencyMonthly: m.agencyMonthly ?? 0, periodDays, agency, agencyCounted,
    profitAfterCosts: profit, spend, net, romi: spend > 0 ? (net / spend) * 100 : null,
  };
}
