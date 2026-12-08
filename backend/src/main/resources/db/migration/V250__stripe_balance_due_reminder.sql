-- Telegram reminder for the staff chat before the balance of an Academy agreement is due: the balance invoice does not
-- exist yet, so someone has to create it from the lead card. Settings per business; progress per agreement
-- (stage 1: a few days before the due date, stage 2: on the due date if there is still no invoice).
ALTER TABLE public.stripe_connection
    ADD COLUMN balance_reminder_enabled     BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN balance_reminder_days_before INTEGER NOT NULL DEFAULT 3 CHECK (balance_reminder_days_before BETWEEN 0 AND 60);

ALTER TABLE public.agreements
    ADD COLUMN balance_reminder_stage INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN balance_reminded_at    TIMESTAMPTZ;
