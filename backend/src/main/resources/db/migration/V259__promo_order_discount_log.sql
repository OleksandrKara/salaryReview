-- What the server-side "one promo discount per order" did (or, in shadow mode, would have done) for each Square order.
CREATE TABLE promo_order_discount_log (
    id                BIGSERIAL PRIMARY KEY,
    business_id       BIGINT      NOT NULL,
    order_id          TEXT        NOT NULL,
    customer_id       TEXT,
    promo_code        TEXT        NOT NULL,
    visit_day         DATE        NOT NULL,
    subtotal_cents    BIGINT      NOT NULL,
    discount_cents    BIGINT      NOT NULL,
    action            TEXT        NOT NULL,   -- WOULD_APPLY (shadow), APPLIED, FAILED
    detail            TEXT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX promo_order_discount_log_order_uq ON promo_order_discount_log (business_id, order_id);
CREATE INDEX promo_order_discount_log_customer_day_idx ON promo_order_discount_log (business_id, customer_id, visit_day);
