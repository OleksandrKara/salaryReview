import test from 'node:test';
import assert from 'node:assert/strict';
import { loadTs } from './_load.mjs';

const T = await loadTs('../app/lib/timeOfDay.ts');

test('times are shown in the US 12 hour form', () => {
  assert.equal(T.fmt12('09:00'), '9:00 AM');
  assert.equal(T.fmt12('12:00'), '12:00 PM');
  assert.equal(T.fmt12('00:00'), '12:00 AM');
  assert.equal(T.fmt12('13:05'), '1:05 PM');
  assert.equal(T.fmt12('23:59'), '11:59 PM');
  assert.equal(T.fmt12(''), '');
});

test('the field turns hour, minutes and AM/PM into a 24 hour value and back', () => {
  assert.equal(T.toValue(12, '00', false), '00:00');
  assert.equal(T.toValue(12, '00', true), '12:00');
  assert.equal(T.toValue(1, '05', true), '13:05');
  assert.equal(T.toValue(8, '45', false), '08:45');
  for (const v of ['00:00', '00:30', '06:15', '11:59', '12:00', '12:45', '13:05', '23:55']) {
    const p = T.parts(v);
    assert.equal(T.toValue(p.h12, p.mm, p.pm), v);
  }
  assert.equal(T.parts(''), null);
  assert.equal(T.parts('24:00'), null);
});

test('typed times are understood in any usual way', () => {
  const p = (t, pm = false) => T.parseTyped(t, pm);
  assert.equal(p('9:30 am'), '09:30');
  assert.equal(p('930a'), '09:30');
  assert.equal(p('1:15pm'), '13:15');
  assert.equal(p('12 am'), '00:00');
  assert.equal(p('12pm'), '12:00');
  assert.equal(p('9'), '09:00');
  assert.equal(p('4', true), '16:00');
  assert.equal(p('4:30', false), '04:30');
  assert.equal(p('13:30'), '13:30');
  assert.equal(p('0'), '00:00');
  assert.equal(p('25:00'), null);
  assert.equal(p('9:75'), null);
  assert.equal(p('13pm'), null);
  assert.equal(p('abc'), null);
});
