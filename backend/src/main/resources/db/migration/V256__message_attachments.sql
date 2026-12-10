-- One attachment store for texts and emails. The table keeps its V69 name so the previous release keeps working
-- during a rolling deploy; existing MMS rows are unchanged. Exactly one of the two owners is set.
ALTER TABLE sms_message_media ALTER COLUMN sms_message_id DROP NOT NULL;
ALTER TABLE sms_message_media ADD COLUMN email_message_id BIGINT REFERENCES email_message (id) ON DELETE CASCADE;
ALTER TABLE sms_message_media ADD COLUMN file_name TEXT;
ALTER TABLE sms_message_media ADD COLUMN size_bytes BIGINT;
ALTER TABLE sms_message_media ADD CONSTRAINT sms_message_media_one_owner
    CHECK ((sms_message_id IS NULL) <> (email_message_id IS NULL));
CREATE INDEX sms_message_media_email_message_id_idx ON sms_message_media (email_message_id)
    WHERE email_message_id IS NOT NULL;

-- The quoted history and signature cut from a received reply, shown on request; body_text stays the clean reply.
ALTER TABLE email_message ADD COLUMN quoted_text TEXT;
