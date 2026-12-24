-- What was last sent to a Google Ads Customer Match list, as one-way hashes only (never the plain email or phone), so each night
-- only the difference (added or removed people) has to go out.
CREATE TABLE customer_match_member (
    business_id BIGINT      NOT NULL REFERENCES business (id),
    list_key    TEXT        NOT NULL,
    member_hash TEXT        NOT NULL,
    kind        TEXT        NOT NULL CHECK (kind IN ('EMAIL', 'PHONE')),
    sent_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, list_key, kind, member_hash)
);
