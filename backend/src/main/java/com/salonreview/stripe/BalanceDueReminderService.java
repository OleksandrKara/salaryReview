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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Tells the staff chat in Telegram that the balance of a signed Academy agreement is about to fall due and no balance
 * invoice exists yet. Nothing is created or sent to the student: someone makes the invoice from the lead card, where it
 * is prefilled from the agreement. First message a few days before the due date (3 by default), a second one on the due
 * date if there is still no invoice.
 */
@Service
public class BalanceDueReminderService {

    private static final Logger log = LoggerFactory.getLogger(BalanceDueReminderService.class);

    public record Settings(boolean enabled, int daysBefore) {
    }

    private record Due(long id, long leadId, String studentName, String courseName, LocalDate startDate,
                       BigDecimal balance, LocalDate dueDate, int stage) {
    }

    private final JdbcTemplate jdbc;
    private final TelegramNotificationService telegram;
    private final Clock clock;
    private final String publicBaseUrl;

    @Autowired
    public BalanceDueReminderService(JdbcTemplate jdbc, TelegramNotificationService telegram,
                                     @Value("${app.public-base-url}") String publicBaseUrl) {
        this(jdbc, telegram, Clock.systemUTC(), publicBaseUrl);
    }

    BalanceDueReminderService(JdbcTemplate jdbc, TelegramNotificationService telegram, Clock clock, String publicBaseUrl) {
        this.jdbc = jdbc;
        this.telegram = telegram;
        this.clock = clock;
        this.publicBaseUrl = publicBaseUrl;
    }

    public Settings get(long businessId) {
        return jdbc.query("SELECT balance_reminder_enabled, balance_reminder_days_before FROM stripe_connection WHERE business_id = ?",
                rs -> rs.next() ? new Settings(rs.getBoolean(1), rs.getInt(2)) : new Settings(true, 3), businessId);
    }

    public Settings save(long businessId, Settings s) {
        if (s.daysBefore() < 0 || s.daysBefore() > 60) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Days must be between 0 and 60");
        }
        int updated = jdbc.update("UPDATE stripe_connection SET balance_reminder_enabled = ?, balance_reminder_days_before = ? "
                + "WHERE business_id = ?", s.enabled(), s.daysBefore(), businessId);
        if (updated == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Save a Stripe key first");
        return get(businessId);
    }

    public int remindBalances() {
        int sent = 0;
        for (long businessId : jdbc.queryForList("SELECT business_id FROM stripe_connection WHERE balance_reminder_enabled", Long.class)) {
            try {
                sent += remind(businessId);
            } catch (RuntimeException e) {
                log.warn("Balance due reminders failed for business {} (retried next run): {}", businessId, e.toString());
            }
        }
        return sent;
    }

    int remind(long businessId) {
        Settings s = get(businessId);
        if (!s.enabled()) return 0;
        LocalDate today = LocalDate.now(clock.withZone(StripeMoney.ZONE));
        // Signed, a balance left, the course not over; no balance invoice that is open or paid; and what the student paid in
        // Stripe since the agreement was made does not already cover the balance (a payment link counts too).
        List<Due> due = jdbc.query("""
                SELECT a.id, a.lead_id, a.student_name, a.course_name, a.start_date, a.tuition - a.deposit, a.balance_due_date,
                       a.balance_reminder_stage
                FROM agreements a
                WHERE a.business_id = ? AND a.status = 'SIGNED' AND a.tuition > a.deposit AND a.start_date >= ?
                  AND a.balance_due_date <= ? AND a.balance_reminder_stage < 2
                  AND NOT EXISTS (SELECT 1 FROM stripe_invoice i WHERE i.agreement_id = a.id AND i.kind = 'BALANCE'
                                  AND i.status IN ('OPEN', 'PAID'))
                  AND COALESCE((SELECT sum(p.amount_cents - p.refunded_cents) FROM stripe_payment_seen p
                                WHERE p.business_id = a.business_id AND p.lead_id = a.lead_id AND p.paid_at >= a.created_at), 0)
                      < (a.tuition - a.deposit) * 100
                ORDER BY a.balance_due_date
                """, (rs, i) -> new Due(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getDate(5).toLocalDate(), rs.getBigDecimal(6), rs.getDate(7).toLocalDate(), rs.getInt(8)),
                businessId, java.sql.Date.valueOf(today), java.sql.Date.valueOf(today.plusDays(s.daysBefore())));
        int sent = 0;
        for (Due d : due) {
            int stage = !today.isBefore(d.dueDate()) ? 2 : 1;
            if (stage <= d.stage()) continue; // this stage was already sent
            if (telegram.sendHtmlAlert(businessId, message(d, stage, today), "Open lead",
                    publicBaseUrl + "/admin/leads/" + d.leadId() + "?business=" + businessId)) {
                jdbc.update("UPDATE agreements SET balance_reminder_stage = ?, balance_reminded_at = ? WHERE id = ?",
                        stage, Timestamp.from(clock.instant()), d.id());
                jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'PAYMENT', ?, 'system')",
                        d.leadId(), businessId, "Telegram reminder: balance " + StripeMoney.format(d.balance().movePointRight(2).longValue(), "usd")
                                + " due " + d.dueDate() + ", no invoice yet");
                sent++;
            }
        }
        return sent;
    }

    static String message(Due d, int stage, LocalDate today) {
        long days = ChronoUnit.DAYS.between(today, d.dueDate());
        String when = days > 0 ? "due in " + days + (days == 1 ? " day" : " days") + ", " + d.dueDate()
                : days == 0 ? "due today" : "overdue by " + (-days) + (days == -1 ? " day" : " days") + ", " + d.dueDate();
        return "💵 <b>Balance " + (stage == 2 ? "is due" : "coming due") + "</b>\n"
                + TelegramNotificationService.escapeHtml(d.studentName()) + ", "
                + TelegramNotificationService.escapeHtml(d.courseName()) + ", starts " + d.startDate() + "\n"
                + "Balance " + StripeMoney.format(d.balance().movePointRight(2).longValue(), "usd") + " " + when
                + ". No balance invoice yet: open the lead and create the Balance invoice.";
    }
}
