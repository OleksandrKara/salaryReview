import test from 'node:test';
import assert from 'node:assert/strict';
import { loadTs } from './_load.mjs';

const E = await loadTs('../app/lib/timecardErrors.ts');

test('Russian screens get Russian reasons, English stays as written', () => {
  assert.equal(E.tcErrorText('The end time is still in the future', 'RU'), 'Конец ещё в будущем. Укажите время не позже текущего момента.');
  assert.equal(E.tcErrorText('The end time is still in the future', 'EN'), 'The end time is still in the future');
  assert.equal(E.tcErrorText('The end time is still in the future', null), 'The end time is still in the future');
});

test('the appointment reason keeps its time', () => {
  assert.equal(
    E.tcErrorText('You still have an appointment at 4:30 PM today. Confirm the day after it', 'RU'),
    'Сегодня у вас ещё есть запись на 4:30 PM. Подтвердите день после неё.',
  );
});

test('an unknown reason is shown as the server wrote it', () => {
  assert.equal(E.tcErrorText('Something new', 'RU'), 'Something new');
});
