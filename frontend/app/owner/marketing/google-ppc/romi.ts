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
  /** The costs behind {@code profit} apart from the agency share and the ad spend, for "Show calculation". */
  lines: { label: string; value: number }[];
}

/**
 * Profit per division. SERVICES (the first division when there is none) uses the business cost assumptions, every other
 * one its own. The agency's fee is one bill, so it is shared in proportion to ad spend. With {@code ahead} the money
 * still to collect is added to revenue (and, for Services, one more set of materials per lead who owes it).
 */
export function divisionResults(rows: DivisionInput[], m: Margins | null, periodDays: number, ahead = false): DivisionResult[] {
  const totalSpend = rows.reduce((t, r) => t + r.figures.spend, 0);
  const main = rows.some((r) => r.key === 'SERVICES') ? 'SERVICES' : rows[0]?.key;
  const pool = (m?.agencyMonthly ?? 0) * (periodDays / DAYS_PER_MONTH);
  return rows.map((r) => {
    const f = r.figures;
    const left = ahead ? f.left : 0;
    const revenue = f.collected + f.returningCollected + left;
    const agency = totalSpend > 0 ? pool * (f.spend / totalSpend) : r.key === main ? pool : 0;
    const missing: string[] = [];
    const lines: { label: string; value: number }[] = [];
    const cost = (label: string, value: number) => lines.push({ label, value });
    if (r.key === main) {
      if (m) {
        cost('Master share', revenue * (m.masterPct / 100));
        cost('Card fee', revenue * (m.squarePct / 100));
        cost('Materials', m.materialPerProcedure * (f.procedures + (ahead ? f.leftLeads : 0)));
      } else missing.push('materials', 'master share', 'Square fee');
    } else {
      const a = r.assumptions;
      const stripe = f.stripeRevenue + left;
      const square = Math.max(0, revenue - stripe);
      if (a?.processingPct == null) missing.push('Stripe fee %'); else cost('Stripe fee', stripe * (a.processingPct / 100));
      if (a?.processingFixed == null) missing.push('Stripe fee per payment'); else cost('Stripe fee per payment', f.stripePayments * a.processingFixed);
      if (a?.materialPerStudent == null) missing.push('kit per student'); else cost('Student kits', f.procedures * a.materialPerStudent);
      if (a?.instructorPct == null) missing.push('instructor share'); else cost('Instructor share', revenue * (a.instructorPct / 100));
      if (m && square > 0) cost('Card fee', square * (m.squarePct / 100));
    }
    const profit = revenue - lines.reduce((t, l) => t + l.value, 0) - agency - f.spend;
    return {
      key: r.key, spend: f.spend, leads: f.leads, payers: f.payers, revenue, agency, profit, missing, lines,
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
  const lines = new Map<string, number>();
  rows.forEach((r) => r.lines.forEach((l) => lines.set(l.label, (lines.get(l.label) ?? 0) + l.value)));
  return {
    lines: [...lines].map(([label, value]) => ({ label, value })),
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
