-- Since mid November the Square booking created the marketing contact of a site consultation a moment before the site's own
-- call, so the contact kept an empty landing page and the CRM's per-page conversions (Consultations booked) missed it
-- while Google Ads counted it. The page is in the booking's submission: copy it onto the contact.
UPDATE marketing.contacts c SET landing_page_slug = s.landing_page_slug, variant_name = COALESCE(NULLIF(c.variant_name, ''), s.variant_name)
FROM (
    SELECT DISTINCT ON (square_booking_id) square_booking_id, landing_page_slug, variant_name
    FROM marketing.submissions
    WHERE square_booking_id IS NOT NULL AND COALESCE(landing_page_slug, '') <> ''
    ORDER BY square_booking_id, occurred_at DESC
) s
WHERE s.square_booking_id = c.square_booking_id AND COALESCE(c.landing_page_slug, '') = '';
