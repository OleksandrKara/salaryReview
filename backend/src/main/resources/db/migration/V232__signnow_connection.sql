-- SignNow integration, stage 1 (Academy student agreements): per-business connection settings and
-- an invite usage counter. Both tables live in public.
-- client_secret and refresh_token are AES-GCM ciphertext (SeoCredentialCipher). The SignNow
-- password is never stored; account_email is what SignNow itself reports for the connected user.
CREATE TABLE public.signnow_connection (
    business_id             BIGINT PRIMARY KEY REFERENCES public.business(id),
    environment             TEXT NOT NULL DEFAULT 'SANDBOX' CHECK (environment IN ('SANDBOX', 'PRODUCTION')),
    client_id               TEXT,
    client_secret_encrypted TEXT,
    refresh_token_encrypted TEXT,
    account_email           TEXT,
    connected_at            TIMESTAMPTZ,
    last_checked_at         TIMESTAMPTZ,
    last_error              TEXT
);

CREATE TABLE public.signnow_invite_usage (
    id          BIGSERIAL PRIMARY KEY,
    business_id BIGINT NOT NULL REFERENCES public.business(id),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    document_id TEXT NOT NULL,
    lead_id     BIGINT
);

CREATE INDEX signnow_invite_usage_business_created_idx
    ON public.signnow_invite_usage (business_id, created_at);
