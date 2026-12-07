-- Stripe webhooks: one signing secret per mode (encrypted like the keys) and the events already handled.
ALTER TABLE public.stripe_connection
    ADD COLUMN test_webhook_secret_encrypted TEXT,
    ADD COLUMN live_webhook_secret_encrypted TEXT,
    ADD COLUMN last_webhook_at TIMESTAMPTZ;

CREATE TABLE public.stripe_webhook_event (
    business_id BIGINT      NOT NULL REFERENCES public.business(id),
    event_id    TEXT        NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, event_id)
);
