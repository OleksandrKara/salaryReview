-- Square refunds, one row per refund. A refund leaves the original order and payment looking untouched in the mirror
-- (Square records it as a separate negative "return" order), so this table is how the system learns that money went back.
-- decision is the manager's call on pay: NULL = not looked at yet, SALON = the salon covers it, PROVIDER = taken from the
-- technician (adjustment_id then points at the manual adjustment that did it).
CREATE TABLE square_refund (
    id                BIGSERIAL   PRIMARY KEY,
    business_id       BIGINT      NOT NULL REFERENCES business(id),
    square_refund_id  TEXT        NOT NULL,
    payment_id        TEXT,
    refund_order_id   TEXT,
    original_order_id TEXT,
    square_customer_id TEXT,
    amount_cents      BIGINT      NOT NULL,
    status            TEXT,
    reason            TEXT,
    refunded_at       TIMESTAMPTZ NOT NULL,
    alerted_at        TIMESTAMPTZ,
    decision          TEXT,
    decision_note     TEXT,
    adjustment_id     BIGINT,
    decided_by        TEXT,
    decided_at        TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (business_id, square_refund_id)
);
CREATE INDEX idx_square_refund_business_time ON square_refund (business_id, refunded_at);
CREATE INDEX idx_square_refund_original_order ON square_refund (business_id, original_order_id);
