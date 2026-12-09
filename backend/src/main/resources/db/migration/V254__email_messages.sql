-- Manual email in the Messages inbox: per-business mailbox credentials (encrypted), every email, and an opt-out list.
CREATE TABLE email_connection (
    business_id                  BIGINT PRIMARY KEY REFERENCES business (id),
    provider                     TEXT        NOT NULL DEFAULT 'SMTP' CHECK (provider IN ('GMAIL', 'SMTP')),
    from_address                 TEXT,
    from_name                    TEXT,
    signature                    TEXT,
    gmail_service_account_encrypted TEXT,
    smtp_host                    TEXT,
    smtp_port                    INTEGER,
    imap_host                    TEXT,
    imap_port                    INTEGER,
    mail_password_encrypted      TEXT,
    sending_enabled              BOOLEAN     NOT NULL DEFAULT FALSE,
    daily_limit                  INTEGER     NOT NULL DEFAULT 40,
    last_checked_at              TIMESTAMPTZ,
    send_error                   TEXT,
    receive_error                TEXT,
    last_polled_at               TIMESTAMPTZ,
    updated_at                   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE email_message (
    id               BIGSERIAL PRIMARY KEY,
    business_id      BIGINT      NOT NULL REFERENCES business (id),
    direction        TEXT        NOT NULL CHECK (direction IN ('IN', 'OUT')),
    from_address     TEXT        NOT NULL,
    to_address       TEXT        NOT NULL,
    subject          TEXT        NOT NULL,
    body_text        TEXT        NOT NULL,
    message_id       TEXT,
    in_reply_to      TEXT,
    "references"     TEXT,
    -- Conversation key: the client's E.164 phone, or 'email:<address>' for a contact without a phone.
    thread_key       TEXT        NOT NULL,
    phone_number     TEXT,
    lead_id          BIGINT,
    status           TEXT        NOT NULL CHECK (status IN ('SENDING', 'SENT', 'FAILED', 'RECEIVED')),
    error            TEXT,
    sent_by          BIGINT,
    read_at          TIMESTAMPTZ,
    manual_unread_at TIMESTAMPTZ,
    telegram_alerted_at TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX email_message_thread_idx ON email_message (business_id, thread_key, created_at);
CREATE INDEX email_message_to_idx ON email_message (business_id, lower(to_address));
CREATE INDEX email_message_unread_idx ON email_message (business_id, thread_key) WHERE direction = 'IN' AND read_at IS NULL;
-- The poller sees the same mail again on every run; the Message-ID makes that harmless.
CREATE UNIQUE INDEX email_message_inbound_uidx ON email_message (business_id, message_id) WHERE direction = 'IN';

CREATE TABLE email_suppression (
    business_id   BIGINT      NOT NULL REFERENCES business (id),
    email_address TEXT        NOT NULL,
    reason        TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (business_id, email_address)
);
