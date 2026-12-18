package com.salonreview.sms;

import com.salonreview.telegram.TelegramNotificationService;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Every morning, one message to the staff chat: today's visits that carry a promo discount, with the time, the client
 * and the artist, so nobody forgets it at checkout. It says whether the system adds the discount by itself or the
 * manager has to ({@link PromoOrderDiscountService.Mode}).
 */
@Component
public class PromoVisitsMorningAlert {

    private static final Logger log = LoggerFactory.getLogger(PromoVisitsMorningAlert.class);
    private static final String SQUARE_CUSTOMER_URL = "https://app.squareup.com/dashboard/customers/directory/customer/";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private final JdbcTemplate jdbc;
    private final PromoOrderDiscountService orders;
    private final TelegramNotificationService telegram;
    private final Clock clock;

    @Autowired
    public PromoVisitsMorningAlert(JdbcTemplate jdbc, PromoOrderDiscountService orders, TelegramNotificationService telegram) {
        this(jdbc, orders, telegram, Clock.systemUTC());
    }

    PromoVisitsMorningAlert(JdbcTemplate jdbc, PromoOrderDiscountService orders, TelegramNotificationService telegram, Clock clock) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.telegram = telegram;
        this.clock = clock;
    }

    @Scheduled(cron = "0 0 8 * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "promoVisitsMorningAlert", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    public void send() {
        for (long businessId : orders.businesses()) {
            try {
                String text = message(businessId);
                if (text == null) continue;
                // The claim comes first: a second firing of the job the same day finds it taken and sends nothing.
                java.sql.Date day = java.sql.Date.valueOf(clock.instant().atZone(SameDayRebookingTriggerService.SALON_ZONE).toLocalDate());
                int claimed = jdbc.update("INSERT INTO promo_morning_alert_sent (business_id, alert_day) VALUES (?, ?) ON CONFLICT DO NOTHING", businessId, day);
                if (claimed == 0) continue;
                if (!telegram.sendPlainText(businessId, text)) {
                    jdbc.update("DELETE FROM promo_morning_alert_sent WHERE business_id = ? AND alert_day = ?", businessId, day);
                }
            } catch (RuntimeException e) {
                log.warn("Promo visits morning list failed for business {}: {}", businessId, e.toString());
            }
        }
    }

    String message(long businessId) {
        LocalDate today = clock.instant().atZone(SameDayRebookingTriggerService.SALON_ZONE).toLocalDate();
        Instant from = today.atStartOfDay(SameDayRebookingTriggerService.SALON_ZONE).toInstant();
        Instant to = today.plusDays(1).atStartOfDay(SameDayRebookingTriggerService.SALON_ZONE).toInstant();
        List<String> lines = new ArrayList<>();
        jdbc.query("SELECT b.start_at, b.seller_note, c.given_name, c.family_name, b.appointment_segments_json::text, c.phone_number, b.square_customer_id FROM square_booking b "
                        + "LEFT JOIN square_customer c ON c.business_id = b.business_id AND c.square_customer_id = b.square_customer_id "
                        + "WHERE b.business_id = ? AND b.status IN ('ACCEPTED', 'PENDING') AND b.start_at >= ? AND b.start_at < ? "
                        + "AND b.seller_note LIKE ? AND b.seller_note NOT LIKE ? ORDER BY b.start_at",
                rs -> {
                    String given = rs.getString(3) == null ? "" : rs.getString(3).trim();
                    String family = rs.getString(4) == null ? "" : rs.getString(4).trim();
                    String name = (given + (family.isEmpty() ? "" : " " + family.charAt(0) + ".")).trim();
                    String amount = rs.getString(2) != null && rs.getString(2).contains("Win-back promo") ? "$5" : "$10";
                    String tech = technician(businessId, rs.getString(5));
                    StringBuilder line = new StringBuilder(TIME.format(rs.getTimestamp(1).toInstant().atZone(SameDayRebookingTriggerService.SALON_ZONE)) + "  "
                            + (name.isEmpty() ? "client" : name) + (tech == null ? "" : ", " + tech) + "  (" + amount + ")");
                    // One tap to the client's lead card in the CRM, and one to the Square profile.
                    String lead = telegram.leadLinkForPhone(rs.getString(6), businessId);
                    if (lead != null) line.append("\nCRM: ").append(lead);
                    String customerId = rs.getString(7);
                    if (customerId != null && !customerId.isBlank()) line.append("\nSquare: ").append(SQUARE_CUSTOMER_URL).append(customerId);
                    lines.add(line.toString());
                },
                businessId, Timestamp.from(from), Timestamp.from(to), "%" + PromoVisitDayEnrollmentService.AUTO_NOTE_MARK + "%",
                "%" + PromoVisitDayEnrollmentService.NOT_APPLIED_MARK + "%");
        if (lines.isEmpty()) return null;
        String how = orders.mode() == PromoOrderDiscountService.Mode.LIVE
                ? "The discount is added to the order by itself. If it is missing on an order of $99 or more, add 'Same-Day Rebooking Auto-Discount' once."
                : "Add the discount by hand, ONCE per order, if it is $99 or more: 'Same-Day Rebooking Auto-Discount' (one discount for the whole order, not per item).";
        return "🎁 Promo visits today\n" + String.join("\n\n", lines) + "\n\n" + how;
    }

    private String technician(long businessId, String segmentsJson) {
        if (segmentsJson == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"teamMemberId\"\\s*:\\s*\"([^\"]+)\"").matcher(segmentsJson);
        if (!m.find()) return null;
        List<String> names = jdbc.queryForList("SELECT p.display_name FROM providers p JOIN provider_square_member m ON m.provider_id = p.id "
                + "WHERE p.business_id = ? AND m.square_team_member_id = ? LIMIT 1", String.class, businessId, m.group(1));
        return names.isEmpty() ? null : names.get(0).split(" ")[0];
    }
}
