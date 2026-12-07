-- Stripe payment history import. stripe_payment_seen makes the timeline entry of a payment happen once
-- (keyed by the charge id); payments that cannot be tied to exactly one lead wait in stripe_unmatched_payment.
CREATE TABLE public.stripe_payment_seen (
    business_id    BIGINT      NOT NULL REFERENCES public.business(id),
    stripe_id      TEXT        NOT NULL,
    lead_id        BIGINT      NOT NULL REFERENCES public.lead_intake(id) ON DELETE CASCADE,
    livemode       BOOLEAN     NOT NULL,
    amount_cents   BIGINT      NOT NULL,
    refunded_cents BIGINT      NOT NULL DEFAULT 0,
    currency       TEXT        NOT NULL,
    description    TEXT,
    paid_at        TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (business_id, stripe_id)
);

CREATE TABLE public.stripe_unmatched_payment (
    business_id    BIGINT      NOT NULL REFERENCES public.business(id),
    stripe_id      TEXT        NOT NULL,
    livemode       BOOLEAN     NOT NULL,
    reason         TEXT        NOT NULL CHECK (reason IN ('NO_MATCH', 'AMBIGUOUS', 'NO_CONTACT')),
    email          TEXT,
    phone          TEXT,
    payer_name     TEXT,
    amount_cents   BIGINT      NOT NULL,
    refunded_cents BIGINT      NOT NULL DEFAULT 0,
    currency       TEXT        NOT NULL,
    description    TEXT,
    paid_at        TIMESTAMPTZ NOT NULL,
    candidate_lead_ids TEXT,
    PRIMARY KEY (business_id, stripe_id)
);
