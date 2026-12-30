-- IP address and device of the person who made or approved a time record change, for audit.
ALTER TABLE timecard_audit ADD COLUMN IF NOT EXISTS actor_ip VARCHAR(64);
ALTER TABLE timecard_audit ADD COLUMN IF NOT EXISTS actor_user_agent VARCHAR(300);
