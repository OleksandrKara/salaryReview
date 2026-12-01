-- SignNow stage 2: Academy enrollment agreements created from the lead card.

-- The SignNow template built from the server-generated agreement PDF. version is a hash of the
-- text and field layout it was built from, so a changed text asks for a new template.
ALTER TABLE public.signnow_connection
    ADD COLUMN agreement_template_id         TEXT,
    ADD COLUMN agreement_template_version    TEXT,
    ADD COLUMN agreement_template_created_at TIMESTAMPTZ;

-- No foreign key to lead_intake on purpose: a signed agreement is a legal record and must not
-- disappear with (or block the cleanup of) a lead row.
CREATE TABLE public.agreements (
    id                       BIGSERIAL PRIMARY KEY,
    business_id              BIGINT        NOT NULL REFERENCES public.business(id),
    lead_id                  BIGINT        NOT NULL,
    signnow_document_id      TEXT,
    status                   TEXT          NOT NULL DEFAULT 'DRAFT'
        CHECK (status IN ('DRAFT', 'SENT', 'VIEWED', 'SIGNED', 'DECLINED', 'EXPIRED', 'VOIDED')),
    student_name             TEXT          NOT NULL,
    student_email            TEXT          NOT NULL,
    certificate_name         TEXT          NOT NULL,
    course_name              TEXT          NOT NULL,
    start_date               DATE          NOT NULL,
    tuition                  NUMERIC(10,2) NOT NULL,
    deposit                  NUMERIC(10,2) NOT NULL DEFAULT 1000,
    balance_due_date         DATE          NOT NULL,
    signing_link             TEXT,
    signed_at                TIMESTAMPTZ,
    -- The signed PDF with SignNow's history pages (the signature certificate) and the raw audit trail.
    signed_pdf               BYTEA,
    audit_trail              TEXT,
    webhook_token            TEXT          NOT NULL UNIQUE,
    webhook_secret_encrypted TEXT,
    webhook_subscription_ids TEXT,
    last_error               TEXT,
    created_by               TEXT,
    created_at               TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at               TIMESTAMPTZ   NOT NULL DEFAULT now(),
    last_status_at           TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CHECK (deposit >= 0 AND deposit <= tuition)
);
CREATE INDEX agreements_lead_idx ON public.agreements (business_id, lead_id, id DESC);
CREATE INDEX agreements_open_idx ON public.agreements (status) WHERE status IN ('DRAFT', 'SENT', 'VIEWED');
-- One live (or being created) agreement per lead: two parallel clicks cannot make two links.
CREATE UNIQUE INDEX agreements_one_active_idx ON public.agreements (business_id, lead_id)
    WHERE status IN ('DRAFT', 'SENT', 'VIEWED');

-- A test agreement on a fictional student, to check the SignNow side without touching any lead.
-- command is picked up by a background job ('CREATE' or 'CLEANUP').
CREATE TABLE public.signnow_trial (
    business_id      BIGINT PRIMARY KEY REFERENCES public.business(id),
    command          TEXT CHECK (command IN ('CREATE', 'CLEANUP')),
    document_id      TEXT,
    signing_link     TEXT,
    subscription_ids TEXT,
    report           TEXT,
    pdf              BYTEA,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
