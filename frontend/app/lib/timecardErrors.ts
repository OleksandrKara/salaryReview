import type { Language } from './types';

// The time card server answers in English. Yana and the other technicians read Russian, so the reasons they can hit are
// translated here; anything not listed is shown as the server wrote it.
const RU: Record<string, string> = {
  'End must be after start': 'Конец должен быть позже начала.',
  'Enter both the start and the end of every block': 'Укажите начало и конец у каждого блока.',
  'Invalid time block': 'Некорректный блок времени.',
  'Invalid time': 'Некорректное время.',
  'Invalid date': 'Некорректная дата.',
  'Invalid date range': 'Некорректный период.',
  'Times are required': 'Укажите время.',
  'Too many time blocks': 'Слишком много блоков времени.',
  'Time blocks must not overlap': 'Блоки времени не должны пересекаться.',
  'The same block is listed twice': 'Один и тот же блок указан дважды.',
  'All times must be on the selected day': 'Всё время должно быть в пределах выбранного дня.',
  'You cannot enter time that has not started yet': 'Нельзя указать время, которое ещё не наступило.',
  'The end time is still in the future': 'Конец ещё в будущем. Укажите время не позже текущего момента.',
  'A day cannot be longer than 16 hours': 'День не может быть длиннее 16 часов.',
  'Keep at least one block, or cancel the shift': 'Оставьте хотя бы один блок или отмените смену.',
  'Cannot confirm a future day': 'Нельзя подтвердить день, который ещё не наступил.',
  'Cannot change a future day': 'Нельзя изменить день, который ещё не наступил.',
  'Answer the break questions': 'Ответьте на вопросы о перерывах.',
  'Enter when the break was': 'Укажите, когда был перерыв.',
  'Give a short reason for the missed break': 'Коротко напишите причину пропущенного перерыва.',
  'Give a short reason': 'Коротко напишите причину.',
  'A short reason is required': 'Нужна короткая причина.',
  'Reason is too long': 'Причина слишком длинная.',
  'A meal under 30 minutes needs a short reason': 'Обед короче 30 минут: нужна короткая причина.',
  'Break end must be after its start': 'Конец перерыва должен быть позже его начала.',
  'Breaks must be inside the work day': 'Перерывы должны быть внутри рабочего дня.',
  'Meal must be inside the work day': 'Обед должен быть внутри рабочего дня.',
  'Breaks must not overlap': 'Перерывы не должны пересекаться.',
  'Invalid break time': 'Некорректное время перерыва.',
  'Too many breaks': 'Слишком много перерывов.',
  'There is no proposed break to confirm': 'Нет предложенного перерыва для подтверждения.',
  'A meal waiver is only allowed on days up to 6 hours': 'Отказ от обеда (meal waiver) возможен только в дни до 6 часов.',
  'Sign the meal waiver first': 'Сначала подпишите отказ от обеда (meal waiver).',
  'Only W2 employees can have a meal waiver': 'Отказ от обеда доступен только сотрудникам W-2.',
  'No work recorded for this day': 'В этот день нет записанной работы.',
  'A note is required for a manually added shift': 'Для смены, добавленной вручную, нужен комментарий.',
  'Add a note to say why there were no hours this day': 'Напишите комментарий, почему в этот день не было часов.',
  'These hours come from Square. Ask your manager to adjust them': 'Эти часы пришли из Square. Попросите менеджера их изменить.',
  'This shift is a Square timecard. Delete it in Square and it disappears here': 'Эта смена взята из Square. Удалите её в Square, и она исчезнет здесь.',
  'This shift is already in Square. Ask your manager to remove it': 'Эта смена уже в Square. Попросите менеджера её убрать.',
  'Only a shift you added by hand can be cancelled. Ask your manager for other days': 'Отменить можно только смену, добавленную вами вручную. По другим дням обратитесь к менеджеру.',
  'Nothing to cancel on this day': 'В этот день нечего отменять.',
  'This day is not cancelled': 'Этот день не отменён.',
  'There are no hours on this day. Cancel the shift instead': 'В этот день нет часов. Отмените смену.',
  'The worker has not confirmed this day yet': 'Сотрудник ещё не подтвердил этот день.',
  'This day is already approved. Ask your manager to reopen it or to adjust the hours': 'День уже одобрен. Попросите менеджера открыть его снова или изменить часы.',
  'Day already approved': 'День уже одобрен.',
  'Square timecard is not synced yet. Try again in a minute': 'Таймкарта Square ещё не загрузилась. Повторите через минуту.',
  'Type your full name to sign': 'Введите полное имя, чтобы подписать.',
};

const APPOINTMENT = /^You still have an appointment at (.+) today\. Confirm the day after it$/;

export function tcErrorText(message: string, lang: Language | null): string {
  if (lang !== 'RU') return message;
  const known = RU[message];
  if (known) return known;
  const m = APPOINTMENT.exec(message);
  if (m) return `Сегодня у вас ещё есть запись на ${m[1]}. Подтвердите день после неё.`;
  return message;
}
