-- One service is enough: Free Fix with the author as the variation. Whether it was a fix or a redo comes from the time spent
-- (up to 60 minutes is a fix, more is a redo), so the separate Redo variations are gone.
DELETE FROM fix_service_variation WHERE kind = 'REDO';
