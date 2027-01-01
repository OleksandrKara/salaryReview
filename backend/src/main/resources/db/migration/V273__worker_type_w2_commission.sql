-- A third kind of worker: W2 employee paid a percentage of service revenue (piece rate). Until a person is switched to
-- it, nothing changes for anyone.
ALTER TABLE providers DROP CONSTRAINT IF EXISTS providers_worker_type_check;
ALTER TABLE providers ADD CONSTRAINT providers_worker_type_check CHECK (worker_type IN ('W2', 'W2_COMMISSION', '1099'));
