import test from 'node:test';
import assert from 'node:assert/strict';
import { loadTs } from './_load.mjs';

const S = await loadTs('../app/lib/smsEncoding.ts');

test('plain text is billed in 160 character parts, an emoji turns the whole text into 70 character parts', () => {
  assert.equal(S.needsUnicode('Hi Jane, see you at 2:00 pm!'), false);
  assert.equal(S.smsParts('a'.repeat(160)), 1);
  assert.equal(S.smsParts('a'.repeat(161)), 2);
  const text = 'a'.repeat(100) + ' \u{1F64F}';
  assert.equal(S.needsUnicode(text), true);
  assert.equal(S.smsParts(text), 2);
  assert.deepEqual(S.unicodeCost(text), { now: 2, plain: 1 });
  assert.equal(S.unicodeCost('plain'), null);
});

test('curly quotes and long dashes count as special too', () => {
  assert.equal(S.needsUnicode('it’s'), true);
  assert.equal(S.needsUnicode('wait — what'), true);
  assert.equal(S.needsUnicode("it's é"), false);
});
