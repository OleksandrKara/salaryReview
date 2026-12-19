-- One row per paid Square order with a same-day rebooking or win-back discount, so the check-it message goes out once.
CREATE TABLE promo_payment_alert (
    business_id     BIGINT      NOT NULL REFERENCES business(id),
    square_order_id TEXT        NOT NULL,
    sent_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, square_order_id)
);
