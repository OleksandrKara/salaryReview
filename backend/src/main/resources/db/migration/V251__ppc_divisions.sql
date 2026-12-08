-- Business divisions (directions) for the Google PPC report. A division belongs to a business; adding one is a row here,
-- not code. SERVICES is every business's default and keeps its costs in margin_assumptions.
CREATE TABLE public.business_division (
    business_id BIGINT  NOT NULL REFERENCES public.business(id),
    key         TEXT    NOT NULL CHECK (key ~ '^[A-Z][A-Z0-9_]{0,29}$' AND key <> 'ALL'),
    name        TEXT    NOT NULL,
    sort_order  INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (business_id, key)
);
INSERT INTO public.business_division (business_id, key, name, sort_order)
SELECT id, 'SERVICES', 'Services', 0 FROM public.business;
INSERT INTO public.business_division (business_id, key, name, sort_order)
SELECT id, 'ACADEMY', 'Academy', 1 FROM public.business WHERE id = 2;

-- Only the owner's own choices are stored; a campaign without a row is assigned by its name and shown as automatic.
CREATE TABLE public.ad_campaign_division (
    business_id  BIGINT      NOT NULL,
    campaign_id  BIGINT      NOT NULL,
    division_key TEXT        NOT NULL,
    updated_by   TEXT,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, campaign_id),
    FOREIGN KEY (business_id, division_key) REFERENCES public.business_division (business_id, key) ON DELETE CASCADE
);

-- Rough costs of every division other than SERVICES. NULL means "not set" and is shown as such, never guessed.
CREATE TABLE public.division_assumptions (
    business_id          BIGINT        NOT NULL,
    division_key         TEXT          NOT NULL,
    processing_pct       NUMERIC(5,2)  CHECK (processing_pct >= 0 AND processing_pct < 100),
    processing_fixed     NUMERIC(10,2) CHECK (processing_fixed >= 0 AND processing_fixed <= 100),
    material_per_student NUMERIC(10,2) CHECK (material_per_student >= 0 AND material_per_student <= 10000),
    instructor_pct       NUMERIC(5,2)  CHECK (instructor_pct >= 0 AND instructor_pct < 100),
    updated_by           TEXT,
    updated_at           TIMESTAMPTZ   NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, division_key),
    FOREIGN KEY (business_id, division_key) REFERENCES public.business_division (business_id, key) ON DELETE CASCADE
);
-- Estimate: Stripe's standard US card rate. Affirm, Klarna and bank payments are charged differently.
INSERT INTO public.division_assumptions (business_id, division_key, processing_pct, processing_fixed, updated_by)
SELECT business_id, key, 2.90, 0.30, 'estimate' FROM public.business_division WHERE key = 'ACADEMY';

-- Which invoice a payment paid, so the report never counts an invoice and its charge twice.
ALTER TABLE public.stripe_payment_seen ADD COLUMN stripe_invoice_id TEXT;
