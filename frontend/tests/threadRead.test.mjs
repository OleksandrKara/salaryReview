import test from 'node:test';
import assert from 'node:assert/strict';
import { loadTs } from './_load.mjs';

const { newestInboundId, hasNewInbound } = await loadTs('../app/admin/messages/threadRead.ts');

const m = (id, direction) => ({ id, direction });

test('newest inbound id ignores outbound texts', () => {
  assert.equal(newestInboundId([m(1, 'INBOUND'), m(5, 'OUTBOUND'), m(3, 'INBOUND')]), 3);
  assert.equal(newestInboundId([m(2, 'OUTBOUND')]), 0);
  assert.equal(newestInboundId([]), 0);
});

test('a refresh without a new client text does not count as read on arrival', () => {
  const shown = [m(1, 'INBOUND'), m(2, 'OUTBOUND'), m(3, 'INBOUND')];
  assert.equal(hasNewInbound(newestInboundId(shown), shown), false);
  assert.equal(hasNewInbound(3, [...shown, m(4, 'OUTBOUND')]), false);
});

test('a new client text is detected', () => {
  assert.equal(hasNewInbound(3, [m(1, 'INBOUND'), m(3, 'INBOUND'), m(7, 'INBOUND')]), true);
  assert.equal(hasNewInbound(0, [m(1, 'INBOUND')]), true);
});
