import test from 'node:test';
import assert from 'node:assert/strict';
import { loadTs } from './_load.mjs';

const { BASIC_COURSE_DATES_2027, upcomingBasicDates, isBasicCourse } = await loadTs('../app/admin/leads/[id]/basicCourseDates.ts');

test('the 2027 schedule has twelve Basic courses in date order', () => {
  assert.equal(BASIC_COURSE_DATES_2027.length, 12);
  const starts = BASIC_COURSE_DATES_2027.map((d) => d.start);
  assert.deepEqual([...starts].sort(), starts);
  assert.equal(starts[0], '2027-01-25');
  assert.equal(starts[11], '2027-12-06');
});

test('only dates after today are offered', () => {
  assert.equal(upcomingBasicDates('2026-12-04').length, 12);
  assert.deepEqual(upcomingBasicDates('2027-06-07').map((d) => d.start).slice(0, 2), ['2027-07-12', '2027-08-23']);
  assert.equal(upcomingBasicDates('2027-12-06').length, 0);
});

test('Basic courses are recognised by name', () => {
  assert.equal(isBasicCourse('Brows Basic Course (Shading, Ombre)'), true);
  assert.equal(isBasicCourse('Nano Brows: Machine Hairstrokes Basic Course'), true);
  assert.equal(isBasicCourse('Advanced Lip Blush'), false);
});
