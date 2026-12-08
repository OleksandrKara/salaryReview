-- A Telegram reminder to the staff chat when an invoice was sent and is still not paid. Settings per business on the
-- Stripe settings page; repeat 0 means one reminder per invoice (the sent state is on stripe_invoice).
ALTER TABLE public.stripe_connection
    ADD COLUMN unpaid_reminder_enabled      BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN unpaid_reminder_hours        INTEGER NOT NULL DEFAULT 48 CHECK (unpaid_reminder_hours BETWEEN 1 AND 720),
    ADD COLUMN unpaid_reminder_repeat_hours INTEGER NOT NULL DEFAULT 0  CHECK (unpaid_reminder_repeat_hours BETWEEN 0 AND 720);
