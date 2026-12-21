-- The level (1 to 5) the owner has set for an hourly (W2) master. Levels are never changed by the system: it only shows who qualifies
-- for the next one and who no longer meets their own.
CREATE TABLE provider_level (
    business_id BIGINT NOT NULL REFERENCES business (id),
    provider_id BIGINT NOT NULL REFERENCES providers (id) ON DELETE CASCADE,
    level       SMALLINT NOT NULL CHECK (level BETWEEN 1 AND 5),
    set_by      VARCHAR(100),
    set_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, provider_id)
);
