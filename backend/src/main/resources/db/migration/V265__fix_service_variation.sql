-- The Square service variations that are free fixes ("Fix (before 14 days)"). A fix is a booking of this service, not a note or a
-- receipt line, so the quality register reads it from the bookings. One row per business and variation.
CREATE TABLE fix_service_variation (
    business_id         BIGINT NOT NULL REFERENCES business(id),
    square_variation_id TEXT   NOT NULL,
    label               TEXT   NOT NULL,
    PRIMARY KEY (business_id, square_variation_id)
);
INSERT INTO fix_service_variation (business_id, square_variation_id, label)
SELECT id, 'MHCKXSEVI2K725EPF4OTLIQY', 'Fix (before 14 days)' FROM business WHERE id = 1;
