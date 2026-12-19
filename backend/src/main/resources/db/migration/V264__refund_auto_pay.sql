-- A Square refund now takes itself out of the technician's pay: the system adds a "Square refund" deduction (and, when the tip went
-- back too, a flat tip deduction) dated the day of the refund. These columns tie each such adjustment to its refund.
ALTER TABLE manual_adjustment ADD COLUMN square_refund_id TEXT;
CREATE INDEX idx_manual_adjustment_refund ON manual_adjustment (square_refund_id) WHERE square_refund_id IS NOT NULL;
ALTER TABLE square_refund ADD COLUMN payment_total_cents BIGINT;
ALTER TABLE square_refund ADD COLUMN payment_tip_cents BIGINT;
-- Every refund read before this release is left as it was: pay for those periods was settled without them.
UPDATE square_refund SET decision = 'BEFORE_AUTO', decided_by = 'system', decided_at = now() WHERE decision IS NULL;
-- The 2026-09-18 refund was already deducted by hand (manual adjustment 26): do not deduct it a second time.
UPDATE square_refund SET decision = 'MANUAL', adjustment_id = 26, decision_note = 'deducted by hand'
 WHERE square_refund_id LIKE 'Ttgj2sneok%' AND EXISTS (SELECT 1 FROM manual_adjustment WHERE id = 26);
