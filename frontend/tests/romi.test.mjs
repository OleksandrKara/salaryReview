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
  for (const pick of [(r) => r.spend, (r) => r.revenue, (r) => r.profit]) {
    assert.equal(R.roundToSum(out.map(pick)).reduce((a, b) => a + b, 0), Math.round(pick(total)));
  }
});

test('services alone matches the single business formula', () => {
  const [s] = R.divisionResults([rows[0]], { ...m, agencyMonthly: 700 }, 7);
  assert.ok(Math.abs(s.romi - R.romiPercent(3000.5, 900.33, 5, { ...m, agencyMonthly: 700 }, 7)) < 1e-9);
});

test('without saved assumptions the agency fee is the 700 estimate and Services costs are listed as not set', () => {
  const out = R.divisionResults(rows, null, 365.25 / 12);
  assert.ok(Math.abs(out[0].agency + out[1].agency - 700) < 1e-9);
  assert.deepEqual(out[0].missing, ['materials', 'master share', 'Square fee']);
});
