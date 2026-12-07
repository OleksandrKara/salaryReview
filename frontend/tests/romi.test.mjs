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
