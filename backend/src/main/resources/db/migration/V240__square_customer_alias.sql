-- Square merges duplicate customer profiles into a new one and keeps the old ids on bookings, orders and
-- payments written before the merge. A lead made after the merge points at another id than the payments, so
-- Collected missed them. old_id -> current_id (the surviving profile) lets the lead find all of them.
-- current_id NULL: Square could not resolve the id (deleted); looked at again after a week.
CREATE TABLE public.square_customer_alias (
    business_id bigint NOT NULL REFERENCES business(id),
    old_id      text   NOT NULL,
    current_id  text,
    checked_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, old_id)
);
CREATE INDEX square_customer_alias_current_idx ON public.square_customer_alias (business_id, current_id);
