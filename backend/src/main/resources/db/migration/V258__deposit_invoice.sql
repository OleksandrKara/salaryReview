-- PMU deposit invoices in Square: the ones sent from the app and, for the reminders, every deposit invoice of the location.
CREATE TABLE deposit_invoice (
    id                      BIGSERIAL PRIMARY KEY,
    business_id             BIGINT      NOT NULL,
    lead_id                 BIGINT,
    request_id              TEXT,
    square_invoice_id       TEXT,
    square_order_id         TEXT,
    square_customer_id      TEXT,
    invoice_number          TEXT,
    origin                  TEXT        NOT NULL DEFAULT 'APP',   -- APP: sent from the app, SQUARE: made in Square
    is_deposit              BOOLEAN,                               -- null until the order was looked at
    status                  TEXT        NOT NULL DEFAULT 'CREATING',
    amount_cents            BIGINT      NOT NULL DEFAULT 0,
    paid_cents              BIGINT      NOT NULL DEFAULT 0,
    due_date                DATE,
    public_url              TEXT,
    recipient_email         TEXT,
    recipient_name          TEXT,
    last_error              TEXT,
    created_by              TEXT,
    invoice_created_at      TIMESTAMPTZ,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    appointment_at          TIMESTAMPTZ,                           -- the visit the reminders were last planned for
    reminded_3d_at          TIMESTAMPTZ,
    reminded_1d_at          TIMESTAMPTZ,
    last_seen_at            TIMESTAMPTZ
);
CREATE UNIQUE INDEX deposit_invoice_square_uq ON deposit_invoice (business_id, square_invoice_id) WHERE square_invoice_id IS NOT NULL;
CREATE UNIQUE INDEX deposit_invoice_request_uq ON deposit_invoice (business_id, request_id) WHERE request_id IS NOT NULL;
CREATE INDEX deposit_invoice_customer_idx ON deposit_invoice (business_id, square_customer_id);
CREATE INDEX deposit_invoice_open_idx ON deposit_invoice (business_id) WHERE status IN ('UNPAID', 'PARTIALLY_PAID', 'SCHEDULED');
