-- A letter sent from a designed template: the HTML the client received and which template it was.
ALTER TABLE email_message ADD COLUMN html_body TEXT;
ALTER TABLE email_message ADD COLUMN template_key TEXT;
