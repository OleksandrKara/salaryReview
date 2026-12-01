-- One row per Square order whose same-day rebooking discount went over the promo amount, so staff are told once.
CREATE TABLE IF NOT EXISTS public.rebooking_discount_overage_alert (
    id BIGSERIAL PRIMARY KEY,
    business_id BIGINT NOT NULL REFERENCES public.business(id),
    square_order_id TEXT NOT NULL,
    applied_cents INT NOT NULL,
    allowed_cents INT NOT NULL,
    alerted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    alerted_at TIMESTAMPTZ,
    UNIQUE (business_id, square_order_id)
);
