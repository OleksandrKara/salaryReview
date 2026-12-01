package com.salonreview.square;

import com.salonreview.telegram.TelegramNotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Tells staff when a checkout got more same-day rebooking discount than the promo allows. The promo is a
 * fixed amount (REBOOK10: $10) once per ticket, but the discount can be applied by hand to every line
 * item (four services became $40 off) or twice on one ticket. The orders come from the Square mirror; each
 * is reported once, in the business's staff chat, while the client is often still in the salon.
 */
@Service
public class RebookingDiscountOverageService {

    private static final Logger log = LoggerFactory.getLogger(RebookingDiscountOverageService.class);
    static final String PROMO_CODE = "REBOOK10";
    /** Both the catalog discount ("Same-Day Rebooking Auto-Discount") and the old manual one ("Same day rebooking discount"). */
    static final Pattern DISCOUNT_NAME = Pattern.compile("(?i)same[- ]?day rebooking");
    static final int LOOKBACK_HOURS = 24;
    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("MMM d, h:mm a");

    /** A completed order and what the rebooking discounts on it add up to. */
    record Candidate(long businessId, String orderId, String customerName, Instant closedAt, int appliedCents, int allowedCents) {
    }

    private final JdbcTemplate jdbc;
    private final TelegramNotificationService telegram;

    public RebookingDiscountOverageService(JdbcTemplate jdbc, TelegramNotificationService telegram) {
        this.jdbc = jdbc;
        this.telegram = telegram;
    }

    /** The cents of rebooking discount in an order's discounts JSON; unreadable input counts as none. */
    static int rebookingCents(com.fasterxml.jackson.databind.JsonNode discounts) {
        if (discounts == null || !discounts.isArray()) return 0;
        BigDecimal total = BigDecimal.ZERO;
        for (var d : discounts) {
            String name = d.path("name").asText("");
            if (!DISCOUNT_NAME.matcher(name).find()) continue;
            total = total.add(d.path("appliedMoney").decimalValue());
        }
        return total.movePointRight(2).intValue();
    }

    /** Finds recent orders over the allowed amount and alerts once per order. Returns how many were alerted. */
    public int run() {
        int alerted = 0;
        for (Candidate c : candidates()) {
            Integer inserted = jdbc.queryForObject("""
                    WITH ins AS (INSERT INTO rebooking_discount_overage_alert (business_id, square_order_id, applied_cents, allowed_cents)
                                 VALUES (?, ?, ?, ?) ON CONFLICT (business_id, square_order_id) DO NOTHING RETURNING 1)
                    SELECT count(*)::int FROM ins
                    """, Integer.class, c.businessId(), c.orderId(), c.appliedCents(), c.allowedCents());
            if (inserted == null || inserted == 0) continue;
            boolean sent = telegram.sendPlainText(c.businessId(), message(c));
            jdbc.update("UPDATE rebooking_discount_overage_alert SET alerted = ?, alerted_at = CASE WHEN ? THEN now() END "
                    + "WHERE business_id = ? AND square_order_id = ?", sent, sent, c.businessId(), c.orderId());
            if (sent) alerted++;
        }
        return alerted;
    }

    List<Candidate> candidates() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        return jdbc.query("""
                SELECT o.business_id, o.square_order_id, o.discounts_json::text AS discounts, o.closed_at,
                       trim(coalesce(c.given_name, '') || ' ' || coalesce(c.family_name, '')) AS name, p.discount_cents
                FROM square_order o
                JOIN business_promo_config p ON p.business_id = o.business_id AND p.promo_code = ?
                LEFT JOIN square_customer c ON c.business_id = o.business_id AND c.square_customer_id = o.square_customer_id
                LEFT JOIN rebooking_discount_overage_alert a ON a.business_id = o.business_id AND a.square_order_id = o.square_order_id
                WHERE o.state = 'COMPLETED' AND o.closed_at > now() - make_interval(hours => ?)
                  AND o.discounts_json::text ILIKE '%rebooking%' AND a.id IS NULL
                """, (rs, i) -> {
            int applied;
            try {
                applied = rebookingCents(mapper.readTree(rs.getString("discounts")));
            } catch (Exception e) {
                applied = 0;
            }
            return new Candidate(rs.getLong("business_id"), rs.getString("square_order_id"), rs.getString("name"),
                    rs.getTimestamp("closed_at").toInstant(), applied, rs.getInt("discount_cents"));
        }, PROMO_CODE, LOOKBACK_HOURS).stream().filter(c -> c.appliedCents() > c.allowedCents()).toList();
    }

    static String message(Candidate c) {
        String who = c.customerName() == null || c.customerName().isBlank() ? "A client" : c.customerName();
        String applied = String.format("$%.2f", c.appliedCents() / 100.0);
        String allowed = String.format("$%.2f", c.allowedCents() / 100.0);
        return "⚠️ Same-day rebooking discount is too high\n"
                + who + ", checkout " + WHEN.format(c.closedAt().atZone(LA)) + ": " + applied + " off, should be " + allowed + ".\n"
                + "The discount is " + allowed + " once for the whole ticket, not for each service and not twice. "
                + "Please fix this ticket today.";
    }
}
