-- What a W2 employee paid a percentage of service revenue is paid, per person and per date range (a change starts a new
-- row, the old one is closed), and the city minimum wage by date so each January needs no code change.
CREATE TABLE provider_pay_terms (
    id                  BIGSERIAL PRIMARY KEY,
    business_id         BIGINT        NOT NULL REFERENCES business(id),
    provider_id         BIGINT        NOT NULL REFERENCES providers(id),
    percent             NUMERIC(5, 4) NOT NULL CHECK (percent > 0 AND percent < 1),
    downtime_rate_cents INT           NOT NULL CHECK (downtime_rate_cents > 0),
    bonus_threshold     INT           NOT NULL DEFAULT 30 CHECK (bonus_threshold >= 0),
    bonus_cents         INT           NOT NULL DEFAULT 1000 CHECK (bonus_cents >= 0),
    guarantee_percent   NUMERIC(5, 4) CHECK (guarantee_percent IS NULL OR (guarantee_percent > 0 AND guarantee_percent < 1)),
    revenue_basis       TEXT          NOT NULL DEFAULT 'GROSS' CHECK (revenue_basis IN ('GROSS', 'NET')),
    effective_from      DATE          NOT NULL,
    effective_to        DATE,
    created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CHECK (effective_to IS NULL OR effective_to >= effective_from)
);
CREATE UNIQUE INDEX provider_pay_terms_open ON provider_pay_terms (business_id, provider_id) WHERE effective_to IS NULL;
CREATE INDEX provider_pay_terms_lookup ON provider_pay_terms (business_id, provider_id, effective_from);

CREATE TABLE minimum_wage_rate (
    effective_from DATE PRIMARY KEY,
    cents          INT NOT NULL CHECK (cents > 0),
    note           TEXT
);
INSERT INTO minimum_wage_rate (effective_from, cents, note) VALUES
    ('2026-01-01', 1775, 'City of San Diego'),
    ('2027-01-01', 1835, 'City of San Diego, to be confirmed with the city');
