-- One reply to every incoming text on the closed day, January 1, 2027 (owner request). The Java service also stops
-- by itself at 8 AM Pacific on January 2, 2027, so the row can stay. Switched on for AK.LUX.NAILS only; PMU stays off.
INSERT INTO sms_automation (business_id, automation_key, enabled, updated_by)
SELECT b.id, 'closed_today_autoreply', (b.id = 1), 'migration V272'
FROM business b
WHERE b.id IN (1, 2)
ON CONFLICT DO NOTHING;
