package com.salonreview.square;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * Finds the customer ids that bookings, orders, payments and leads still carry but that no longer exist in
 * the customer mirror (Square merged the profile into another one) and records which profile survived.
 * Reading code expands a lead's customer ids through this table, so money paid under an old id still
 * counts for the lead that points at the new one.
 */
@Service
public class SquareCustomerAliasService {

    private static final Logger log = LoggerFactory.getLogger(SquareCustomerAliasService.class);

    private final JdbcTemplate jdbc;
    private final SquareClientProvider squareClients;

    public SquareCustomerAliasService(JdbcTemplate jdbc, SquareClientProvider squareClients) {
        this.jdbc = jdbc;
        this.squareClients = squareClients;
    }

    /** Resolves up to {@code limit} unknown ids of one business; returns how many aliases were recorded. */
    public int resolveMissing(long businessId, int limit) {
        List<String> missing = jdbc.queryForList("""
                SELECT x.id FROM (
                    SELECT square_customer_id AS id FROM lead_intake WHERE business_id = ?
                    UNION SELECT square_customer_id FROM square_payment WHERE business_id = ?
                    UNION SELECT square_customer_id FROM square_order WHERE business_id = ?
                    UNION SELECT square_customer_id FROM square_booking WHERE business_id = ?
                ) x
                WHERE x.id IS NOT NULL AND x.id <> ''
                  AND NOT EXISTS (SELECT 1 FROM square_customer c WHERE c.business_id = ? AND c.square_customer_id = x.id)
                  AND NOT EXISTS (SELECT 1 FROM square_customer_alias a WHERE a.business_id = ? AND a.old_id = x.id
                                  AND (a.current_id IS NOT NULL OR a.checked_at > now() - interval '7 days'))
                LIMIT ?
                """, String.class, businessId, businessId, businessId, businessId, businessId, businessId, limit);
        if (missing.isEmpty()) return 0;
        Map<String, String> canonical = squareClients.forBusiness(businessId).canonicalCustomerIds(missing);
        int recorded = 0;
        for (String id : missing) {
            String current = canonical.get(id);
            if (current != null && current.equals(id)) current = null; // still its own profile: nothing to map
            jdbc.update("""
                    INSERT INTO square_customer_alias (business_id, old_id, current_id, checked_at) VALUES (?, ?, ?, now())
                    ON CONFLICT (business_id, old_id) DO UPDATE SET current_id = EXCLUDED.current_id, checked_at = now()
                    """, businessId, id, current);
            if (current != null) recorded++;
        }
        log.info("Square customer aliases for business {}: {} ids looked at, {} merged into another profile",
                businessId, missing.size(), recorded);
        return recorded;
    }
}
