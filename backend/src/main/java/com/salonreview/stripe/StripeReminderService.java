package com.salonreview.stripe;

import com.salonreview.telegram.TelegramNotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Tells the staff chat in Telegram when an invoice was sent and is still not paid after a set number of hours (48 by
 * default), like the unsigned agreement reminder. Each invoice is checked with Stripe first, so a paid or voided one
 * is never reminded. Nothing goes to the student. Reminders go out between 9:00 and 20:59 Pacific only.
 */
@Service
public class StripeReminderService {

    private static final Logger log = LoggerFactory.getLogger(StripeReminderService.class);
    private static final java.time.ZoneId ZONE = java.time.ZoneId.of("America/Los_Angeles");

    /** {@code repeatHours} 0 = remind once. */
    public record Settings(boolean enabled, int hours, int repeatHours) {
    }

    private record Due(long id, long leadId, boolean livemode, String studentName, String courseName, long amountCents,
                       LocalDate dueDate, Instant sentAt, int count) {
    }

    private final JdbcTemplate jdbc;
    private final StripeInvoiceService invoices;
    private final TelegramNotificationService telegram;
    private final Clock clock;
    private final String publicBaseUrl;

    @Autowired
    public StripeReminderService(JdbcTemplate jdbc, StripeInvoiceService invoices, TelegramNotificationService telegram,
                                 @Value("${app.public-base-url}") String publicBaseUrl) {
        this(jdbc, invoices, telegram, Clock.systemUTC(), publicBaseUrl);
    }

    StripeReminderService(JdbcTemplate jdbc, StripeInvoiceService invoices, TelegramNotificationService telegram,
                          Clock clock, String publicBaseUrl) {
        this.jdbc = jdbc;
        this.invoices = invoices;
        this.telegram = telegram;
        this.clock = clock;
        this.publicBaseUrl = publicBaseUrl;
    }

    public Settings get(long businessId) {
        return jdbc.query("SELECT unpaid_reminder_enabled, unpaid_reminder_hours, unpaid_reminder_repeat_hours "
                        + "FROM stripe_connection WHERE business_id = ?",
                rs -> rs.next() ? new Settings(rs.getBoolean(1), rs.getInt(2), rs.getInt(3)) : new Settings(true, 48, 0),
                businessId);
    }

    public Settings save(long businessId, Settings s) {
        if (s.hours() < 1 || s.hours() > 720 || s.repeatHours() < 0 || s.repeatHours() > 720) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Hours must be between 1 and 720 (repeat may be 0)");
        }
        int updated = jdbc.update("UPDATE stripe_connection SET unpaid_reminder_enabled = ?, unpaid_reminder_hours = ?, "
                + "unpaid_reminder_repeat_hours = ? WHERE business_id = ?", s.enabled(), s.hours(), s.repeatHours(), businessId);
        if (updated == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Save a Stripe key first");
        return get(businessId);
    }

    /** Sends the due reminders of every business; returns how many were sent. */
    public int remindUnpaid() {
        int sent = 0;
        for (long businessId : jdbc.queryForList(
                "SELECT business_id FROM stripe_connection WHERE unpaid_reminder_enabled", Long.class)) {
            try {
                sent += remind(businessId);
            } catch (RuntimeException e) {
                log.warn("Unpaid invoice reminders failed for business {} (retried next run): {}", businessId, e.toString());
            }
        }
        return sent;
    }

    /** Managers read the chat during the working day: a reminder that falls due at night waits for the morning. */
    static final int FIRST_HOUR = 9;
    static final int LAST_HOUR = 20;

    static boolean withinWorkingHours(Instant now) {
        int hour = now.atZone(ZONE).getHour();
        return hour >= FIRST_HOUR && hour <= LAST_HOUR;
    }

    int remind(long businessId) {
        Settings s = get(businessId);
        if (!s.enabled()) return 0;
        Instant now = clock.instant();
        if (!withinWorkingHours(now)) return 0;
        List<Due> due = jdbc.query("""
                SELECT id, lead_id, livemode, student_name, course_name, amount_cents, due_date, sent_at, reminder_count
                FROM stripe_invoice
                WHERE business_id = ? AND status = 'OPEN' AND sent_at <= ?
                  AND (reminded_at IS NULL OR (? > 0 AND reminded_at <= ?))
                ORDER BY sent_at
                """, (rs, i) -> new Due(rs.getLong(1), rs.getLong(2), rs.getBoolean(3), rs.getString(4), rs.getString(5),
                        rs.getLong(6), rs.getDate(7).toLocalDate(), rs.getTimestamp(8).toInstant(), rs.getInt(9)),
                businessId, Timestamp.from(now.minus(Duration.ofHours(s.hours()))), s.repeatHours(),
                Timestamp.from(now.minus(Duration.ofHours(Math.max(s.repeatHours(), 1)))));
        int sent = 0;
        for (Due d : due) {
            try {
                // The student may have paid since the last check.
                if (!"OPEN".equals(invoices.refresh(businessId, d.leadId(), d.id()).status())) continue;
            } catch (StripeInvoiceException e) {
                // Made in the other mode, or Stripe is away: try again on a later run rather than remind wrongly.
                continue;
            }
            long hours = Duration.between(d.sentAt(), now).toHours();
            if (telegram.sendHtmlAlert(businessId, message(d, hours), "Open lead",
                    publicBaseUrl + "/admin/leads/" + d.leadId() + "?business=" + businessId)) {
                jdbc.update("UPDATE stripe_invoice SET reminded_at = ?, reminder_count = reminder_count + 1 WHERE id = ?",
                        Timestamp.from(now), d.id());
                invoices.event(businessId, d.leadId(), d.livemode(),
                        "Telegram reminder: invoice unpaid for " + hours + " h", "system");
                sent++;
            }
        }
        return sent;
    }

    private static String message(Due d, long hours) {
        String again = d.count() > 0 ? " (reminder " + (d.count() + 1) + ")" : "";
        return (d.livemode() ? "" : "[TEST] ") + "⏰ <b>Invoice not paid</b>" + again + "\n"
                + TelegramNotificationService.escapeHtml(d.studentName()) + ", "
                + StripeMoney.format(d.amountCents(), "usd") + ", "
                + TelegramNotificationService.escapeHtml(d.courseName()) + "\n"
                + "Sent " + hours + " hours ago, due " + d.dueDate() + ".";
    }
}
