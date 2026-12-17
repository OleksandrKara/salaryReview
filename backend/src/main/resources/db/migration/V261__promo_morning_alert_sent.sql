-- The morning promo list goes out once per business per day, even if the scheduler fires twice (a delayed trigger
-- on the other backend after the short ShedLock window).
CREATE TABLE promo_morning_alert_sent (
    business_id BIGINT NOT NULL REFERENCES business(id),
    alert_day   DATE   NOT NULL,
    sent_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, alert_day)
);
