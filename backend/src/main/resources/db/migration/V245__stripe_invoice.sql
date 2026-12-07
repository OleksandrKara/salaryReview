-- Invoices made from a lead card. The row exists before Stripe is called: request_id makes a double click one
-- invoice, and only one invoice of a kind can be in the making for a lead.
CREATE TABLE public.stripe_invoice (
    id                BIGSERIAL PRIMARY KEY,
    business_id       BIGINT      NOT NULL REFERENCES public.business(id),
    lead_id           BIGINT      NOT NULL REFERENCES public.lead_intake(id) ON DELETE CASCADE,
    agreement_id      BIGINT      REFERENCES public.agreements(id) ON DELETE SET NULL,
    stripe_invoice_id TEXT,
    request_id        TEXT        NOT NULL,
    livemode          BOOLEAN     NOT NULL,
    kind              TEXT        NOT NULL CHECK (kind IN ('DEPOSIT', 'BALANCE', 'CUSTOM')),
    status            TEXT        NOT NULL CHECK (status IN ('CREATING', 'OPEN', 'PAID', 'VOID', 'UNCOLLECTIBLE')),
    student_name      TEXT        NOT NULL,
    student_email     TEXT        NOT NULL,
    course_name       TEXT        NOT NULL,
    amount_cents      BIGINT      NOT NULL,
    discount_cents    BIGINT      NOT NULL DEFAULT 0,
    discount_reason   TEXT,
    payment_methods   TEXT        NOT NULL,
    hosted_url        TEXT,
    due_date          DATE        NOT NULL,
    sent_at           TIMESTAMPTZ,
    paid_at           TIMESTAMPTZ,
    overdue_at        TIMESTAMPTZ,
    reminded_at       TIMESTAMPTZ,
    reminder_count    INTEGER     NOT NULL DEFAULT 0,
    last_error        TEXT,
    created_by        TEXT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (business_id, request_id)
);
CREATE UNIQUE INDEX stripe_invoice_making_idx ON public.stripe_invoice (business_id, lead_id, kind) WHERE status = 'CREATING';
CREATE UNIQUE INDEX stripe_invoice_stripe_idx ON public.stripe_invoice (business_id, stripe_invoice_id);
CREATE INDEX stripe_invoice_lead_idx ON public.stripe_invoice (business_id, lead_id);
