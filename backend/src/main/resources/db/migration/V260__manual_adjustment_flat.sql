-- A flat adjustment moves a provider's payout by exactly this amount: no commission, no service count, no revenue.
ALTER TABLE manual_adjustment ADD COLUMN kind TEXT NOT NULL DEFAULT 'SERVICE';
ALTER TABLE manual_adjustment ADD COLUMN flat_amount NUMERIC(12,2) NOT NULL DEFAULT 0;
