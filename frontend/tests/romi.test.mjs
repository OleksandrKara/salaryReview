import test from 'node:test';
import assert from 'node:assert/strict';
import { loadTs } from './_load.mjs';

const R = await loadTs('../app/owner/marketing/google-ppc/romi.ts');
const m = { materialPerProcedure: 50, masterPct: 45, squarePct: 3, agencyMonthly: 0 };

test('profit takes the master share, the card fee and materials off revenue', () => {
  // 10 procedures, $6,000 revenue: 6000 * 0.52 = 3120, minus 10 * 50 = 2620
  assert.equal(R.profitAfterCosts(6000, 10, m), 2620);
});

test('romi is profit after spend over spend', () => {
  // (2620 - 1000) / 1000 = 162%
  assert.equal(Math.round(R.romiPercent(6000, 1000, 10, m)), 162);
});

test('romi is empty without spend and negative when ads cost more than profit', () => {
  assert.equal(R.romiPercent(500, 0, 1, m), null);
  assert.ok(R.romiPercent(500, 1000, 1, m) < 0);
});

test('the agency fee is spread over the days of the period', () => {
  const withFee = { ...m, agencyMonthly: 700 };
  // A 30.4375 day period carries one month: 2620 - 700
  assert.ok(Math.abs(R.profitAfterCosts(6000, 10, withFee, 365.25 / 12) - 1920) < 1e-9);
  // 7 days carry about a quarter of a month
  assert.ok(Math.abs(R.profitAfterCosts(6000, 10, withFee, 7) - (2620 - 700 * 7 / (365.25 / 12))) < 1e-9);
  // Without a period length nothing is charged
  assert.equal(R.profitAfterCosts(6000, 10, withFee), 2620);
});

test('the breakdown reproduces the ROMI of the card step by step', () => {
  const withFee = { ...m, agencyMonthly: 700 };
  // 4150 collected + 4450 left, 20 procedures, $2,034 spend, 26 days
  const b = R.romiBreakdown(4150, 4450, 2034, 20, withFee, 26);
  assert.equal(b.revenue, 8600);
  assert.equal(Math.round(b.master), 3870);
  assert.equal(Math.round(b.square), 258);
  assert.equal(b.materials, 1000);
  assert.equal(Math.round(b.agency), 598);
  assert.equal(Math.round(b.profitAfterCosts), 2874);
  assert.equal(Math.round(b.net), 840);
  // the same percentage the card prints
  assert.equal(Math.round(b.romi), Math.round(R.romiPercent(8600, 2034, 20, withFee, 26)));
});

test('the breakdown says when the agency fee is left out and when there is no spend', () => {
  const withFee = { ...m, agencyMonthly: 700 };
  const noDates = R.romiBreakdown(1000, 0, 500, 2, withFee, 0);
  assert.equal(noDates.agencyCounted, false);
  assert.equal(noDates.agency, 0);
  assert.equal(R.romiBreakdown(1000, 0, 0, 2, withFee, 10).romi, null);
});

const figures = (o) => ({ spend: 0, leads: 0, payers: 0, collected: 0, returningCollected: 0, stripeRevenue: 0, stripePayments: 0, left: 0, leftLeads: 0, procedures: 0, ...o });
const unset = { processingPct: 2.9, processingFixed: 0.3, materialPerStudent: null, instructorPct: null };
const rows = [
  { key: 'SERVICES', figures: figures({ spend: 900.33, leads: 20, payers: 6, collected: 3000.5, procedures: 5 }), assumptions: null },
  { key: 'ACADEMY', figures: figures({ spend: 300.34, leads: 4, payers: 1, collected: 1000.5, stripeRevenue: 1000.5, stripePayments: 1, procedures: 1 }), assumptions: unset },
];

test('divisions add up to the total and share the agency fee by spend', () => {
  const out = R.divisionResults(rows, { ...m, agencyMonthly: 700 }, 365.25 / 12);
  const total = R.totalResult(out);
  assert.ok(Math.abs(out[0].agency + out[1].agency - 700) < 1e-9);
  assert.ok(Math.abs(out[0].agency / out[1].agency - 900.33 / 300.34) < 1e-9);
  assert.ok(Math.abs(total.profit - (out[0].profit + out[1].profit)) < 1e-9);
  assert.ok(Math.abs(total.revenue - 4001) < 1e-9);
  assert.deepEqual(out[1].missing, ['kit per student', 'instructor share']);
  // The steps of "Show calculation" add up to the profit.
  const steps = total.revenue - total.lines.reduce((t, l) => t + l.value, 0) - total.agency - total.spend;
  assert.ok(Math.abs(steps - total.profit) < 1e-9);
  for (const pick of [(r) => r.spend, (r) => r.revenue, (r) => r.profit]) {
    assert.equal(R.roundToSum(out.map(pick)).reduce((a, b) => a + b, 0), Math.round(pick(total)));
  }
});

test('services alone matches the single business formula', () => {
  const [s] = R.divisionResults([rows[0]], { ...m, agencyMonthly: 700 }, 7);
  assert.ok(Math.abs(s.romi - R.romiPercent(3000.5, 900.33, 5, { ...m, agencyMonthly: 700 }, 7)) < 1e-9);
});

test('without saved assumptions Services costs are listed as not set and no agency fee is invented', () => {
  const out = R.divisionResults(rows, null, 365.25 / 12);
  assert.equal(out[0].agency + out[1].agency, 0);
  assert.deepEqual(out[0].missing, ['materials', 'master share', 'Square fee']);
});

test('with left to collect: more revenue, its costs, one more set of materials per lead who owes; totals add up', () => {
  const fig = (o) => ({ spend: 0, clicks: 0, leads: 0, payers: 0, collected: 0, returningCollected: 0, returningPayers: 0, stripeRevenue: 0,
    stripePayments: 0, left: 0, leftLeads: 0, procedures: 0, campaignMismatch: 0, ...o });
  const mm = { materialPerProcedure: 50, masterPct: 45, squarePct: 3, agencyMonthly: 0 };
  const rows = [
    { key: 'SERVICES', figures: fig({ spend: 1690, collected: 4150, left: 4450, leftLeads: 6, procedures: 11 }), assumptions: null },
    { key: 'ACADEMY', figures: fig({ spend: 344 }), assumptions: { processingPct: 2.9, processingFixed: 0.3, materialPerStudent: 0, instructorPct: 0 } },
  ];
  const now = R.divisionResults(rows, mm, 26, false);
  const ahead = R.divisionResults(rows, mm, 26, true);
  // Services ahead: (4150 + 4450) * 0.52 - 50 * (11 + 6) - 1690
  assert.equal(Math.round(ahead[0].profit), Math.round(8600 * 0.52 - 850 - 1690));
  assert.ok(ahead[0].profit > now[0].profit);
  // Academy has nothing left: the same
  assert.equal(Math.round(ahead[1].profit), Math.round(now[1].profit));
  const total = R.totalResult(ahead);
  assert.equal(Math.round(total.profit), Math.round(ahead[0].profit + ahead[1].profit));
});
