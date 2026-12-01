-- The test agreement can be checked again after its link was opened, and records the webhook
-- deliveries SignNow makes for it.
ALTER TABLE public.signnow_trial DROP CONSTRAINT signnow_trial_command_check;
ALTER TABLE public.signnow_trial
    ADD CONSTRAINT signnow_trial_command_check CHECK (command IN ('CREATE', 'CHECK', 'CLEANUP')),
    ADD COLUMN webhook_token            TEXT,
    ADD COLUMN webhook_secret_encrypted TEXT,
    ADD COLUMN webhook_events           TEXT;
