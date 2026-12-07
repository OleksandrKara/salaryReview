-- A Telegram reminder to the staff chat when an Academy agreement was sent and is still not signed.
-- Settings per business (the SignNow settings page edits them); the sent state is kept per agreement.
-- repeat_hours 0 means one reminder per agreement.
ALTER TABLE public.signnow_connection
    ADD COLUMN unsigned_reminder_enabled      BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN unsigned_reminder_hours        INTEGER NOT NULL DEFAULT 48 CHECK (unsigned_reminder_hours BETWEEN 1 AND 720),
    ADD COLUMN unsigned_reminder_repeat_hours INTEGER NOT NULL DEFAULT 0  CHECK (unsigned_reminder_repeat_hours BETWEEN 0 AND 720);

ALTER TABLE public.agreements
    ADD COLUMN reminded_at     TIMESTAMPTZ,
    ADD COLUMN reminder_count  INTEGER NOT NULL DEFAULT 0;
