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

/** Used while the owner has saved no cost assumptions; shown as an estimate. */
export const DEFAULT_AGENCY_MONTHLY = 700;

export interface DivisionInput {
  key: string;
  figures: {
    spend: number; leads: number; payers: number; collected: number; returningCollected: number;
    stripeRevenue: number; stripePayments: number; left: number; leftLeads: number; procedures: number;
  };
  assumptions: { processingPct: number | null; processingFixed: number | null; materialPerStudent: number | null; instructorPct: number | null } | null;
}

export interface DivisionResult {
  key: string;
  spend: number;
  leads: number;
  payers: number;
  revenue: number;
  cac: number | null;
  roas: number | null;
  /** Revenue minus the named costs, the agency share and the ad spend. */
  profit: number;
  romi: number | null;
  perDollar: number | null;
  agency: number;
  /** Costs nobody has filled in: profit is too high by whatever they are. */
  missing: string[];
}

/**
 * Profit per division. SERVICES (the first division when there is none) uses the business cost assumptions, every other
 * one its own. The agency's fee is one bill, so it is shared in proportion to ad spend. With {@code ahead} the money
 * still to collect is added to revenue (and, for Services, one more set of materials per lead who owes it).
 */
export function divisionResults(rows: DivisionInput[], m: Margins | null, periodDays: number, ahead = false): DivisionResult[] {
  const totalSpend = rows.reduce((t, r) => t + r.figures.spend, 0);
  const main = rows.some((r) => r.key === 'SERVICES') ? 'SERVICES' : rows[0]?.key;
  const pool = (m ? m.agencyMonthly ?? 0 : DEFAULT_AGENCY_MONTHLY) * (periodDays / DAYS_PER_MONTH);
  return rows.map((r) => {
    const f = r.figures;
    const left = ahead ? f.left : 0;
    const revenue = f.collected + f.returningCollected + left;
    const agency = totalSpend > 0 ? pool * (f.spend / totalSpend) : r.key === main ? pool : 0;
    const missing: string[] = [];
    let costs = 0;
    if (r.key === main) {
      if (m) costs = revenue * ((m.masterPct + m.squarePct) / 100) + m.materialPerProcedure * (f.procedures + (ahead ? f.leftLeads : 0));
      else missing.push('materials', 'master share', 'Square fee');
    } else {
      const a = r.assumptions;
      const stripe = f.stripeRevenue + left;
      const square = Math.max(0, revenue - stripe);
      if (a?.processingPct == null) missing.push('Stripe fee %'); else costs += stripe * (a.processingPct / 100);
      if (a?.processingFixed == null) missing.push('Stripe fee per payment'); else costs += f.stripePayments * a.processingFixed;
      if (a?.materialPerStudent == null) missing.push('kit per student'); else costs += f.procedures * a.materialPerStudent;
      if (a?.instructorPct == null) missing.push('instructor share'); else costs += revenue * (a.instructorPct / 100);
      if (m) costs += square * (m.squarePct / 100);
    }
    const profit = revenue - costs - agency - f.spend;
    return {
      key: r.key, spend: f.spend, leads: f.leads, payers: f.payers, revenue, agency, profit, missing,
      cac: f.payers > 0 && f.spend > 0 ? f.spend / f.payers : null,
      roas: f.spend > 0 ? revenue / f.spend : null,
      romi: f.spend > 0 ? (profit / f.spend) * 100 : null,
      perDollar: f.spend > 0 ? profit / f.spend : null,
    };
  });
}

/** The whole business is the sum of its divisions. */
export function totalResult(rows: DivisionResult[]): DivisionResult {
  const sum = (pick: (r: DivisionResult) => number) => rows.reduce((t, r) => t + pick(r), 0);
  const spend = sum((r) => r.spend);
  const payers = sum((r) => r.payers);
  const revenue = sum((r) => r.revenue);
  const profit = sum((r) => r.profit);
  return {
    key: 'ALL', spend, payers, revenue, profit, leads: sum((r) => r.leads), agency: sum((r) => r.agency),
    missing: [...new Set(rows.flatMap((r) => r.missing))],
    cac: payers > 0 && spend > 0 ? spend / payers : null,
    roas: spend > 0 ? revenue / spend : null,
    romi: spend > 0 ? (profit / spend) * 100 : null,
    perDollar: spend > 0 ? profit / spend : null,
  };
}

/** Whole dollars for a column so that the rows add up to the rounded total (largest remainder). */
export function roundToSum(values: number[]): number[] {
  const out = values.map(Math.floor);
  let missing = Math.round(values.reduce((t, v) => t + v, 0)) - out.reduce((t, v) => t + v, 0);
  const order = values.map((v, i) => [v - Math.floor(v), i]).sort((a, b) => b[0] - a[0]);
  for (const [, i] of order) {
    if (missing <= 0) break;
    out[i] += 1;
    missing -= 1;
  }
  return out;
}
