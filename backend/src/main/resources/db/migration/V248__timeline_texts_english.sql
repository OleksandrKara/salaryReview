-- The timeline of a lead is read in English: agreement and Stripe entries were written in Russian. Same wording, translated.
-- Only rows that still contain Cyrillic and are of these two types are touched; a second run changes nothing.
UPDATE lead_events SET text = regexp_replace(
    replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(
        text,
        'Договор заменён новой версией', 'Agreement replaced by a new version'),
        'Договор создан: ', 'Agreement created: '),
        'Договор отозван', 'Agreement revoked'),
        'Договор подписан: ', 'Agreement signed: '),
        'Договор отклонён: ', 'Agreement declined: '),
        'Напоминание в Telegram: договор не подписан уже ', 'Telegram reminder: agreement unsigned for '),
        'напоминание в Telegram: счёт не оплачен уже ', 'Telegram reminder: invoice unpaid for '),
        'оплата счёта не прошла: ', 'invoice payment failed: '),
        'счёт создан: ', 'invoice created: '),
        'счёт отправлен на ', 'invoice sent to '),
        ', оплатить до ', ', due '),
        'счёт отозван: ', 'invoice voided: '),
        'счёт оплачен: ', 'invoice paid: '),
        'счёт просрочен: ', 'invoice overdue: '),
        ' из оплаты ', ' of the payment '),
        'возврат ', 'refund '),
        'оплата ', 'payment '),
        ' (возвращено ', ' (refunded '),
        ' от ', ' from '),
    '(unsigned for|unpaid for) ([0-9]+) ч$', '\1 \2 h')
WHERE type IN ('CONTRACT', 'PAYMENT') AND text ~ '[А-Яа-яЁё]';

-- The kind of the invoice, left over after the replacements above.
UPDATE lead_events SET text =
    replace(replace(replace(text, 'депозит $', 'deposit $'), 'остаток $', 'balance $'), 'сумма $', 'amount $')
WHERE type IN ('CONTRACT', 'PAYMENT') AND text ~ '(депозит|остаток|сумма) \$';
