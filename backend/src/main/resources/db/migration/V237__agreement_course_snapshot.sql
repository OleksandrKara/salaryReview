-- Enrollment Agreement v2: every agreement gets its own PDF with Schedule A, made from the course as
-- the website published it at that moment. All columns are nullable: agreements made before v2 have
-- no snapshot.
ALTER TABLE public.agreements
    ADD COLUMN course_slug            TEXT,
    -- The selected course fields plus sourceUrl, fetchedAt and the catalog version.
    ADD COLUMN course_snapshot        JSONB,
    -- SHA-256 of the canonical JSON of the course fields, also printed on Schedule A.
    ADD COLUMN course_snapshot_sha256 TEXT,
    -- Hash of the agreement wording and layout the PDF was made from.
    ADD COLUMN agreement_version      TEXT,
    -- The optional photo and video checkbox, read from SignNow after signing; NULL when it could not
    -- be read (the signed PDF then shows it).
    ADD COLUMN promo_consent          BOOLEAN,
    -- What SignNow returned for the checkboxes at signing, to verify the value above.
    ADD COLUMN checkbox_readout       TEXT;
