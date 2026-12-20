-- Each Free Fix variation in Square names the master whose work is fixed, so the author no longer depends on a note.
ALTER TABLE fix_service_variation ADD COLUMN provider_id BIGINT REFERENCES providers(id);
UPDATE fix_service_variation SET label = 'DO NOT USE - old Fix' WHERE square_variation_id = 'MHCKXSEVI2K725EPF4OTLIQY';
INSERT INTO fix_service_variation (business_id, square_variation_id, label, provider_id)
SELECT 1, v.vid, 'Free Fix: ' || v.name, p.id
FROM (VALUES ('NCCG5L46KTDQGECGCBSS67AZ', 'Bayan', 5), ('LJO33FYTG24QTTD6B7KKFOPG', 'Susan', 8), ('4OHMF3REPQQY5IA2MEFXLJDV', 'Tatiana', 9),
             ('3SRLHWPB4QC7SGGPUMEICCB3', 'Lesya', 16), ('MPE2KQBCF5UFSFAT2R6RCIR3', 'Yana', 43)) AS v(vid, name, pid)
JOIN providers p ON p.id = v.pid AND p.business_id = 1;
INSERT INTO fix_service_variation (business_id, square_variation_id, label)
SELECT id, '4HF4DRVCVBYLPGVG6CYPX73F', 'Free Fix: Other' FROM business WHERE id = 1;
