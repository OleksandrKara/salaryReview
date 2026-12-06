-- A student can take several courses, or the same course on another date: one live (or being created)
-- agreement per lead, course and start date. Two parallel clicks for the same one still cannot make two links.
DROP INDEX IF EXISTS public.agreements_one_active_idx;
CREATE UNIQUE INDEX agreements_one_active_idx ON public.agreements (business_id, lead_id, (COALESCE(course_slug, '')), start_date)
    WHERE status IN ('DRAFT', 'SENT', 'VIEWED');
