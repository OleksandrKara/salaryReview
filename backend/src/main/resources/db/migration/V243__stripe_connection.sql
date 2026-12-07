-- Stripe for Academy payments: per-business keys, one for test mode and one for live mode, encrypted at rest
-- (SeoCredentialCipher). active_mode says which one the app uses; a key is never returned to the browser.
CREATE TABLE public.stripe_connection (
    business_id        BIGINT PRIMARY KEY REFERENCES public.business(id),
    active_mode        TEXT NOT NULL DEFAULT 'TEST' CHECK (active_mode IN ('TEST', 'LIVE')),
    test_key_encrypted TEXT,
    live_key_encrypted TEXT,
    account_name       TEXT,
    checked_mode       TEXT CHECK (checked_mode IN ('TEST', 'LIVE')),
    last_checked_at    TIMESTAMPTZ,
    last_error         TEXT
);
