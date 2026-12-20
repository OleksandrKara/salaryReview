-- The Redo service in Square has one variation per master (the master whose work is redone), like the Free Fix service.
ALTER TABLE fix_service_variation ADD COLUMN kind TEXT NOT NULL DEFAULT 'FIX';
INSERT INTO fix_service_variation (business_id, square_variation_id, label, provider_id, kind)
SELECT 1, v.vid, 'Redo: ' || v.name, p.id, 'REDO'
FROM (VALUES ('XQ4FGBJ7IILVEDJCKGLRKCU7', 'Bayan', 5), ('SZBICH7D27E3XYZB5NAFZB2X', 'Susan', 8), ('DNBGTQRKXP3RFLDUQYZP77QB', 'Tatiana', 9),
             ('QUIJYW3RX6XFEHAB6CKQD6QQ', 'Lesya', 16), ('2Z7D3REBSMNHJ3ZF5M2MMNWD', 'Yana', 43)) AS v(vid, name, pid)
JOIN providers p ON p.id = v.pid AND p.business_id = 1;
