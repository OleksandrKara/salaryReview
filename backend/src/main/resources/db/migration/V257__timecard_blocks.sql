-- Per-appointment time blocks a technician (or approver) entered for a day, and the record of which
-- required breaks were obvious from the pauses between them. Both nullable: older days stay as they are.
ALTER TABLE timecard_review ADD COLUMN blocks_json TEXT;
ALTER TABLE timecard_review ADD COLUMN break_obvious_json TEXT;
