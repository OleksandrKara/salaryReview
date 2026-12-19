package com.salonreview.square;

import com.fasterxml.jackson.databind.JsonNode;
import com.salonreview.telegram.TelegramNotificationService;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Brings Square refunds into the system. Square records a refund as a separate negative order and leaves the original order
 * and payment untouched, so nothing in the mirror shows that money went back. This reads the refunds from Square
 * (the rolling window, and a one-time back-fill for a business that has none yet), stores them in {@code square_refund},
 * and tells the business's Telegram chat once per refund who it was, what was refunded and who did the work, with links.
 * It does not change anyone's pay: whether the technician or the salon bears a refund is a manager's decision
 * ({@code decision} on the row).
 */
@Service
public class SquareRefundService {

    private static final Logger log = LoggerFactory.getLogger(SquareRefundService.class);
    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    private static final Duration WINDOW = Duration.ofDays(3);
    private static final Duration BACKFILL = Duration.ofDays(400);
    /** A refund older than this is stored but not announced (the back-fill, or a long outage). */
    private static final Duration ANNOUNCE_WITHIN = Duration.ofHours(48);
    private static final String SQUARE_CUSTOMER_URL = "https://app.squareup.com/dashboard/customers/directory/customer/";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d", Locale.US);

    private final JdbcTemplate jdbc;
    private final SquareClientProvider squares;
    private final TelegramNotificationService telegram;
    private final String publicBaseUrl;

    public SquareRefundService(JdbcTemplate jdbc, SquareClientProvider squares, TelegramNotificationService telegram,
                               @org.springframework.beans.factory.annotation.Value("${app.public-base-url:https://salon.akluxnails.com}") String publicBaseUrl) {
        this.jdbc = jdbc;
        this.squares = squares;
        this.telegram = telegram;
        this.publicBaseUrl = publicBaseUrl;
    }

    /** Reads the recent refunds of one business from Square, stores them and announces the new ones. Returns how many were new. */
    public int sync(long businessId) {
        Integer have = jdbc.queryForObject("SELECT count(*)::int FROM square_refund WHERE business_id = ?", Integer.class, businessId);
        Instant since = Instant.now().minus(have == null || have == 0 ? BACKFILL : WINDOW);
        SquareClient square = squares.forBusiness(businessId);
        int fresh = 0;
        for (JsonNode r : square.refundsSince(since)) {
            try {
                if (store(businessId, square, r)) fresh++;
            } catch (RuntimeException e) {
                log.warn("Square refund {} for business {} skipped: {}", r.path("id").asText(), businessId, e.toString());
            }
        }
        announce(businessId);
        return fresh;
    }

    /** Inserts or updates one refund; true when it was new. */
    boolean store(long businessId, SquareClient square, JsonNode r) {
        String id = r.path("id").asText(null);
        if (id == null) return false;
        String paymentId = r.path("payment_id").asText(null);
        String originalOrder = null;
        String customerId = null;
        if (paymentId != null) {
            Optional<JsonNode> pay = square.paymentRaw(paymentId);
            if (pay.isPresent()) {
                originalOrder = pay.get().path("order_id").asText(null);
                customerId = pay.get().path("customer_id").asText(null);
            }
        }
        if (customerId == null && originalOrder != null) {
            List<String> c = jdbc.queryForList("SELECT square_customer_id FROM square_order WHERE business_id = ? AND square_order_id = ?", String.class, businessId, originalOrder);
            if (!c.isEmpty()) customerId = c.get(0);
        }
        Instant at = Instant.parse(r.path("created_at").asText());
        int rows = jdbc.update("INSERT INTO square_refund (business_id, square_refund_id, payment_id, refund_order_id, original_order_id, square_customer_id, "
                        + "amount_cents, status, reason, refunded_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (business_id, square_refund_id) DO NOTHING",
                businessId, id, paymentId, r.path("order_id").asText(null), originalOrder, customerId, r.path("amount_money").path("amount").asLong(),
                r.path("status").asText(null), r.path("reason").asText(null), Timestamp.from(at));
        if (rows == 0) {
            jdbc.update("UPDATE square_refund SET status = ? WHERE business_id = ? AND square_refund_id = ?", r.path("status").asText(null), businessId, id);
        }
        return rows == 1;
    }

    private record Row(long id, long businessId, String refundId, String originalOrderId, String customerId, long amountCents, String status,
                       String reason, Instant at, String given, String family, String phone) {}

    private void announce(long businessId) {
        List<Row> rows = jdbc.query("""
                SELECT r.id, r.business_id, r.square_refund_id, r.original_order_id, r.square_customer_id, r.amount_cents, r.status, r.reason, r.refunded_at,
                       c.given_name, c.family_name, c.phone_number
                FROM square_refund r
                LEFT JOIN square_customer c ON c.business_id = r.business_id AND c.square_customer_id = r.square_customer_id
                WHERE r.business_id = ? AND r.alerted_at IS NULL AND r.status IN ('COMPLETED', 'PENDING')
                ORDER BY r.refunded_at
                """, (rs, i) -> new Row(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6), rs.getString(7),
                rs.getString(8), rs.getTimestamp(9).toInstant(), rs.getString(10), rs.getString(11), rs.getString(12)), businessId);
        for (Row r : rows) {
            if (r.at().isBefore(Instant.now().minus(ANNOUNCE_WITHIN))) {
                jdbc.update("UPDATE square_refund SET alerted_at = now() WHERE id = ?", r.id());
                continue;
            }
            // Claim first, so a second backend or a second run cannot announce it twice.
            int claimed = jdbc.update("UPDATE square_refund SET alerted_at = now() WHERE id = ? AND alerted_at IS NULL", r.id());
            if (claimed == 0) continue;
            if (!telegram.sendPlainText(businessId, message(r))) {
                jdbc.update("UPDATE square_refund SET alerted_at = NULL WHERE id = ?", r.id());
            }
        }
    }

    String message(Row r) {
        StringBuilder sb = new StringBuilder("↩️ Refund issued\n");
        String who = name(r.given(), r.family());
        sb.append(who.isEmpty() ? "client" : who).append("  ").append(money(r.amountCents()));
        long original = 0;
        String services = "";
        Instant visit = null;
        if (r.originalOrderId() != null) {
            List<Object[]> o = jdbc.query("SELECT closed_at, line_items_json::text FROM square_order WHERE business_id = ? AND square_order_id = ?",
                    (rs, i) -> new Object[]{rs.getTimestamp(1), rs.getString(2)}, r.businessId(), r.originalOrderId());
            if (!o.isEmpty()) {
                visit = o.get(0)[0] == null ? null : ((Timestamp) o.get(0)[0]).toInstant();
                services = lineNames((String) o.get(0)[1]);
                original = lineTotalCents((String) o.get(0)[1]);
            }
        }
        if (original > 0) sb.append(r.amountCents() >= original ? " (full" : " (part").append(" refund of ").append(money(original)).append(")");
        sb.append("\n");
        if (visit != null || !services.isEmpty()) {
            sb.append("Original visit: ").append(visit == null ? "" : DAY.format(visit.atZone(LA)) + ", ").append(services.isEmpty() ? "" : services).append("\n");
        }
        String tech = visit == null ? "" : technicians(r, visit);
        if (!tech.isEmpty()) sb.append("Work by: ").append(tech).append("\n");
        if (r.reason() != null && !r.reason().isBlank()) sb.append("Reason: ").append(r.reason()).append("\n");
        sb.append("Pay and reports are not changed automatically. If this should come out of the technician's pay, add a Deduction or a Flat amount: ")
                .append(publicBaseUrl).append("/admin/manual-adjustments\n");
        String lead = telegram.leadLinkForPhone(r.phone(), r.businessId());
        if (lead != null) sb.append("CRM: ").append(lead).append("\n");
        if (r.customerId() != null && !r.customerId().isBlank()) sb.append("Square: ").append(SQUARE_CUSTOMER_URL).append(r.customerId());
        return sb.toString().stripTrailing();
    }

    private static String lineNames(String linesJson) {
        List<String> out = new ArrayList<>();
        try {
            for (JsonNode l : new com.fasterxml.jackson.databind.ObjectMapper().readTree(linesJson == null ? "[]" : linesJson)) {
                String n = l.path("name").asText("");
                if (!n.isBlank() && out.size() < 4) out.add(n);
            }
        } catch (Exception e) {
            return "";
        }
        return String.join(" + ", out);
    }

    private static long lineTotalCents(String linesJson) {
        long sum = 0;
        try {
            for (JsonNode l : new com.fasterxml.jackson.databind.ObjectMapper().readTree(linesJson == null ? "[]" : linesJson)) {
                sum += l.path("totalMoney").decimalValue().movePointRight(2).longValue();
            }
        } catch (Exception e) {
            return 0;
        }
        return sum;
    }

    private String technicians(Row r, Instant visit) {
        if (r.customerId() == null) return "";
        LocalDate day = visit.atZone(LA).toLocalDate();
        List<String> segments = jdbc.queryForList("SELECT appointment_segments_json::text FROM square_booking WHERE business_id = ? AND square_customer_id = ? "
                        + "AND start_at >= ? AND start_at < ? AND status IN ('ACCEPTED', 'PENDING', 'COMPLETED')", String.class, r.businessId(), r.customerId(),
                Timestamp.from(day.atStartOfDay(LA).toInstant()), Timestamp.from(day.plusDays(1).atStartOfDay(LA).toInstant()));
        Set<String> names = new LinkedHashSet<>();
        Pattern p = Pattern.compile("\"teamMemberId\"\\s*:\\s*\"([^\"]+)\"");
        for (String s : segments) {
            if (s == null) continue;
            Matcher m = p.matcher(s);
            while (m.find()) {
                List<String> found = jdbc.queryForList("SELECT p.display_name FROM providers p JOIN provider_square_member m ON m.provider_id = p.id "
                        + "WHERE p.business_id = ? AND m.square_team_member_id = ? LIMIT 1", String.class, r.businessId(), m.group(1));
                if (!found.isEmpty()) names.add(found.get(0).split(" ")[0]);
            }
        }
        return String.join(" and ", names);
    }

    private static String name(String given, String family) {
        String g = given == null ? "" : given.trim();
        String f = family == null ? "" : family.trim();
        return (g + (f.isEmpty() ? "" : " " + f.charAt(0) + ".")).trim();
    }

    private static String money(long cents) {
        return String.format("$%.2f", cents / 100.0);
    }
}
