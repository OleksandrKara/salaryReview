package com.salonreview.sms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.square.RebookingDiscountOverageService;
import com.salonreview.telegram.TelegramNotificationService;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Tells the business's Telegram chat, once, when a client has paid an order that carries a same-day rebooking
 * or win-back discount: who the client is, who did the work, what the discount was and how it got there (the
 * system or a person), with links to the lead card and the Square profile. Managers can then check on the spot
 * that the discount was right. An order that took the client over the promo amount for the day is marked.
 */
@Service
public class PromoPaymentAlertService {

    private static final Logger log = LoggerFactory.getLogger(PromoPaymentAlertService.class);
    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    private static final Duration LOOKBACK = Duration.ofHours(3);
    private static final Pattern PROMO_NAME = Pattern.compile("(?i)same[- ]?day rebooking|win[- ]?back");
    private static final Pattern WINBACK_NAME = Pattern.compile("(?i)win[- ]?back");
    private static final String SQUARE_CUSTOMER_URL = "https://app.squareup.com/dashboard/customers/directory/customer/";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final TelegramNotificationService telegram;
    private final RebookingDiscountOverageService overage;
    private final Clock clock;

    @Autowired
    public PromoPaymentAlertService(JdbcTemplate jdbc, TelegramNotificationService telegram, RebookingDiscountOverageService overage) {
        this(jdbc, telegram, overage, Clock.systemUTC());
    }

    PromoPaymentAlertService(JdbcTemplate jdbc, TelegramNotificationService telegram, RebookingDiscountOverageService overage, Clock clock) {
        this.jdbc = jdbc;
        this.telegram = telegram;
        this.overage = overage;
        this.clock = clock;
    }

    private record Order(long businessId, String orderId, String customerId, Instant closedAt, String discounts, String lines, String given,
                         String family, String phone) {}

    /** Sends the message for each newly paid promo order. Returns how many went out. */
    public int run() {
        Instant since = clock.instant().minus(LOOKBACK);
        List<Order> orders = jdbc.query("""
                SELECT o.business_id, o.square_order_id, o.square_customer_id, o.closed_at, o.discounts_json::text AS discounts,
                       o.line_items_json::text AS lines, c.given_name, c.family_name, c.phone_number
                FROM square_order o
                LEFT JOIN square_customer c ON c.business_id = o.business_id AND c.square_customer_id = o.square_customer_id
                LEFT JOIN promo_payment_alert a ON a.business_id = o.business_id AND a.square_order_id = o.square_order_id
                WHERE o.state = 'COMPLETED' AND o.closed_at > ? AND a.square_order_id IS NULL
                  AND (o.discounts_json::text ILIKE '%rebooking%' OR o.discounts_json::text ILIKE '%win-back%' OR o.discounts_json::text ILIKE '%winback%')
                ORDER BY o.closed_at
                """, (rs, i) -> new Order(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant(), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9)), Timestamp.from(since));
        if (orders.isEmpty()) return 0;
        Map<String, RebookingDiscountOverageService.Candidate> over = overage.candidates().stream()
                .collect(Collectors.toMap(RebookingDiscountOverageService.Candidate::orderId, c -> c, (x, y) -> x));
        int sent = 0;
        for (Order o : orders) {
            int claimed = jdbc.update("INSERT INTO promo_payment_alert (business_id, square_order_id) VALUES (?, ?) ON CONFLICT DO NOTHING", o.businessId(), o.orderId());
            if (claimed == 0) continue;
            String text;
            try {
                text = message(o, over.get(o.orderId()));
            } catch (RuntimeException e) {
                log.warn("Promo payment message failed for order {}: {}", o.orderId(), e.toString());
                jdbc.update("DELETE FROM promo_payment_alert WHERE business_id = ? AND square_order_id = ?", o.businessId(), o.orderId());
                continue;
            }
            if (telegram.sendPlainText(o.businessId(), text)) {
                sent++;
                var c = over.get(o.orderId());
                // The "too high" check lives in this message now, so the separate overage alert must not repeat it.
                if (c != null) overage.markAlerted(o.businessId(), o.orderId(), c.appliedCents(), c.allowedCents());
            } else {
                jdbc.update("DELETE FROM promo_payment_alert WHERE business_id = ? AND square_order_id = ?", o.businessId(), o.orderId());
            }
        }
        return sent;
    }

    private String message(Order o, RebookingDiscountOverageService.Candidate over) {
        int applied = 0;
        boolean winback = false;
        Set<String> names = new LinkedHashSet<>();
        try {
            for (JsonNode d : JSON.readTree(o.discounts())) {
                String name = d.path("name").asText("");
                if (!PROMO_NAME.matcher(name).find()) continue;
                applied += d.path("appliedMoney").decimalValue().movePointRight(2).intValue();
                if (WINBACK_NAME.matcher(name).find()) winback = true;
                names.add(name);
            }
        } catch (Exception e) {
            // unreadable discounts: the message still goes out, without an amount
        }
        int allowed = allowedCents(o.businessId(), winback ? "WINBACK5" : "REBOOK10");
        boolean bySystem = Integer.valueOf(1).equals(jdbc.queryForObject(
                "SELECT count(*)::int FROM promo_order_discount_log WHERE business_id = ? AND order_id = ? AND action = 'APPLIED'", Integer.class, o.businessId(), o.orderId()));
        String who = name(o.given(), o.family());
        String tech = technicians(o);
        StringBuilder sb = new StringBuilder("💳 Paid with a promo discount\n");
        sb.append(TIME.format(o.closedAt().atZone(LA))).append("  ").append(who.isEmpty() ? "client" : who)
                .append(tech.isEmpty() ? "" : ", work by " + tech).append("\n");
        String services = serviceNames(o.lines());
        if (!services.isEmpty()) sb.append(services).append("\n");
        sb.append("Discount: ").append(money(applied)).append(" (").append(String.join(", ", names)).append("), ")
                .append(bySystem ? "added by the system" : "added at checkout by a person or a Square rule").append("\n");
        if (over != null) {
            sb.append("⚠️ Too high: ").append(money(over.appliedCents())).append(" off for this client today, should be ").append(money(over.allowedCents()))
                    .append(" once. Please fix today.\n");
        } else if (allowed > 0 && applied == allowed) {
            sb.append("✅ ").append(money(applied)).append(" once, as expected\n");
        } else if (allowed > 0) {
            sb.append("⚠️ Check it: ").append(money(applied)).append(" applied, expected ").append(money(allowed)).append("\n");
        }
        String lead = telegram.leadLinkForPhone(o.phone(), o.businessId());
        if (lead != null) sb.append("CRM: ").append(lead).append("\n");
        if (o.customerId() != null && !o.customerId().isBlank()) sb.append("Square: ").append(SQUARE_CUSTOMER_URL).append(o.customerId());
        return sb.toString().stripTrailing();
    }

    private int allowedCents(long businessId, String code) {
        List<Integer> v = jdbc.queryForList("SELECT discount_cents FROM business_promo_config WHERE business_id = ? AND promo_code = ?", Integer.class, businessId, code);
        return v.isEmpty() || v.get(0) == null ? 0 : v.get(0);
    }

    private static String name(String given, String family) {
        String g = given == null ? "" : given.trim();
        String f = family == null ? "" : family.trim();
        return (g + (f.isEmpty() ? "" : " " + f.charAt(0) + ".")).trim();
    }

    private static String money(int cents) {
        return String.format("$%.2f", cents / 100.0);
    }

    private static String serviceNames(String linesJson) {
        List<String> out = new ArrayList<>();
        try {
            for (JsonNode l : JSON.readTree(linesJson == null ? "[]" : linesJson)) {
                String n = l.path("name").asText("");
                if (!n.isBlank() && out.size() < 4) out.add(n);
            }
        } catch (Exception e) {
            return "";
        }
        return String.join(" + ", out);
    }

    /** First names of the people whose appointments this client had on the day of the payment, from the booking's team members. */
    private String technicians(Order o) {
        if (o.customerId() == null) return "";
        LocalDate day = o.closedAt().atZone(LA).toLocalDate();
        Instant from = day.atStartOfDay(LA).toInstant();
        Instant to = day.plusDays(1).atStartOfDay(LA).toInstant();
        List<String> segments = jdbc.queryForList("SELECT appointment_segments_json::text FROM square_booking WHERE business_id = ? AND square_customer_id = ? "
                + "AND start_at >= ? AND start_at < ? AND status IN ('ACCEPTED', 'PENDING', 'COMPLETED')", String.class, o.businessId(), o.customerId(),
                Timestamp.from(from), Timestamp.from(to));
        Set<String> names = new LinkedHashSet<>();
        Pattern p = Pattern.compile("\"teamMemberId\"\\s*:\\s*\"([^\"]+)\"");
        for (String s : segments) {
            if (s == null) continue;
            Matcher m = p.matcher(s);
            while (m.find()) {
                List<String> found = jdbc.queryForList("SELECT p.display_name FROM providers p JOIN provider_square_member m ON m.provider_id = p.id "
                        + "WHERE p.business_id = ? AND m.square_team_member_id = ? LIMIT 1", String.class, o.businessId(), m.group(1));
                if (!found.isEmpty()) names.add(found.get(0).split(" ")[0]);
            }
        }
        return String.join(" and ", names);
    }
}
