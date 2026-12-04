import test from 'node:test';
import assert from 'node:assert/strict';
import { loadTs } from './_load.mjs';

const a = await loadTs('../app/lib/agreement.ts');
const today = '2026-12-01';
const ok = {
  studentName: 'Jane Fake', studentEmail: 'jane@example.com', certificateName: '', courseSlug: 'bb-glow',
  startDate: '2027-01-15', tuition: '2470', deposit: '1000', balanceDueDate: '2027-01-01',
};

test('balance due date is two weeks before the start, never in the past', () => {
  assert.equal(a.defaultDueDate('2027-01-15', today, 14), '2027-01-01');
  assert.equal(a.defaultDueDate('2027-03-20', today, 14), '2027-03-06');
  assert.equal(a.defaultDueDate('2026-12-05', today, 14), today);
  assert.equal(a.defaultDueDate('', today, 14), '');
});

test('balance in cents, and no balance when the deposit is above the price', () => {
  assert.equal(a.balance('2470', '1000'), 1470);
  assert.equal(a.balance('1000.30', '0.20'), 1000.1);
  assert.equal(a.balance('399', '1000'), null);
  assert.equal(a.balance('', '1000'), null);
  assert.equal(a.balance('100', '-1'), null);
});

test('the default deposit never exceeds a cheaper course', () => {
  assert.equal(a.defaultDeposit('2470', 1000), '1000');
  assert.equal(a.defaultDeposit('399', 1000), '399');
  assert.equal(a.defaultDeposit('', 1000), '1000');
});

test('the first mistake of the form is reported', () => {
  assert.equal(a.draftError(ok, today), null);
  assert.equal(a.draftError({ ...ok, studentEmail: 'x' }, today), 'STUDENT_EMAIL');
  assert.equal(a.draftError({ ...ok, courseSlug: '' }, today), 'COURSE');
  assert.equal(a.draftError({ ...ok, startDate: today }, today), 'START_DATE');
  assert.equal(a.draftError({ ...ok, deposit: '3000' }, today), 'DEPOSIT');
  assert.equal(a.draftError({ ...ok, balanceDueDate: '2027-01-16' }, today), 'BALANCE_DUE_DATE');
});

test('a course without a list price leaves the tuition to be typed', () => {
  assert.equal(a.listPrice(2470), '2470');
  assert.equal(a.listPrice(null), '');
  assert.equal(a.listPrice(undefined), '');
  assert.equal(a.defaultDeposit(a.listPrice(null), 1000), '1000');
  assert.equal(a.draftError({ ...ok, tuition: a.listPrice(null) }, today), 'TUITION');
});

test('money and dates read as in the agreement', () => {
  assert.equal(a.usd(2470), '$2,470');
  assert.equal(a.usd(1470.5), '$1,470.50');
  assert.equal(a.day('2027-01-15', 'en-US'), 'Jan 15, 2027');
});
