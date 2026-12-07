package com.salonreview.signnow;

import com.salonreview.telegram.TelegramNotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Tells the staff chat in Telegram when an agreement was sent to a student and is still not signed after a set
 * number of hours (48 by default). The hours, an optional repeat interval and an on/off switch are per business
 * and editable on the SignNow settings page. Signed, revoked, declined and expired agreements are never reminded.
 */
@Service
public class AgreementReminderService {

    private static final Logger log = LoggerFactory.getLogger(AgreementReminderService.class);

    /** {@code repeatHours} 0 = remind once. */
    public record Settings(boolean enabled, int hours, int repeatHours) {
    }

    private record Due(long id, long leadId, String studentName, String courseName, java.time.LocalDate startDate,
                       String status, Instant createdAt, int count) {
    }

    private final JdbcTemplate jdbc;
    private final TelegramNotificationService telegram;
    private final Clock clock;
    private final String publicBaseUrl;

    @org.springframework.beans.factory.annotation.Autowired
    public AgreementReminderService(JdbcTemplate jdbc, TelegramNotificationService telegram,
                                    @Value("${app.public-base-url}") String publicBaseUrl) {
        this(jdbc, telegram, Clock.systemUTC(), publicBaseUrl);
    }

    AgreementReminderService(JdbcTemplate jdbc, TelegramNotificationService telegram, Clock clock, String publicBaseUrl) {
        this.jdbc = jdbc;
        this.telegram = telegram;
        this.clock = clock;
        this.publicBaseUrl = publicBaseUrl;
    }

    public Settings get(long businessId) {
        return jdbc.query("SELECT unsigned_reminder_enabled, unsigned_reminder_hours, unsigned_reminder_repeat_hours "
                        + "FROM signnow_connection WHERE business_id = ?",
                rs -> rs.next() ? new Settings(rs.getBoolean(1), rs.getInt(2), rs.getInt(3)) : new Settings(true, 48, 0),
                businessId);
    }

    public Settings save(long businessId, Settings s) {
        if (s.hours() < 1 || s.hours() > 720) {
            throw new AgreementException(org.springframework.http.HttpStatus.BAD_REQUEST, "REMINDER_HOURS",
                    "Hours must be between 1 and 720");
        }
        if (s.repeatHours() < 0 || s.repeatHours() > 720) {
            throw new AgreementException(org.springframework.http.HttpStatus.BAD_REQUEST, "REMINDER_REPEAT",
                    "Repeat must be between 0 and 720 hours");
        }
        int updated = jdbc.update("UPDATE signnow_connection SET unsigned_reminder_enabled = ?, unsigned_reminder_hours = ?, "
                + "unsigned_reminder_repeat_hours = ? WHERE business_id = ?", s.enabled(), s.hours(), s.repeatHours(), businessId);
        if (updated == 0) {
            throw new AgreementException(org.springframework.http.HttpStatus.CONFLICT, "NOT_CONNECTED", "SignNow is not connected");
        }
        return get(businessId);
    }

    /** Sends the due reminders of every business; returns how many were sent. */
    public int remindUnsigned() {
        int sent = 0;
        List<Long> businesses = jdbc.queryForList(
                "SELECT business_id FROM signnow_connection WHERE unsigned_reminder_enabled", Long.class);
        for (long businessId : businesses) {
            try {
                sent += remind(businessId);
            } catch (RuntimeException e) {
                log.warn("Unsigned agreement reminders failed for business {} (retried next run): {}", businessId, e.toString());
            }
        }
        return sent;
    }

    int remind(long businessId) {
        Settings s = get(businessId);
        if (!s.enabled()) return 0;
        Instant now = clock.instant();
        Timestamp firstBefore = Timestamp.from(now.minus(Duration.ofHours(s.hours())));
        // Repeat counts from the last reminder; with repeat 0 an agreement is reminded once.
        Timestamp repeatBefore = Timestamp.from(now.minus(Duration.ofHours(Math.max(s.repeatHours(), 1))));
        List<Due> due = jdbc.query("""
                SELECT id, lead_id, student_name, course_name, start_date, status, created_at, reminder_count
                FROM agreements
                WHERE business_id = ? AND status IN ('SENT', 'VIEWED') AND created_at <= ?
                  AND (reminded_at IS NULL OR (? > 0 AND reminded_at <= ?))
                ORDER BY created_at
                """, (rs, i) -> new Due(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getDate(5).toLocalDate(), rs.getString(6), rs.getTimestamp(7).toInstant(), rs.getInt(8)),
                businessId, firstBefore, s.repeatHours(), repeatBefore);
        int sent = 0;
        for (Due d : due) {
            long hours = Duration.between(d.createdAt(), now).toHours();
            if (telegram.sendHtmlAlert(businessId, message(d, hours), "Open lead",
                    publicBaseUrl + "/admin/leads/" + d.leadId() + "?business=" + businessId)) {
                jdbc.update("UPDATE agreements SET reminded_at = ?, reminder_count = reminder_count + 1 WHERE id = ?",
                        Timestamp.from(now), d.id());
                jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'CONTRACT', ?, ?)",
                        d.leadId(), businessId, "Напоминание в Telegram: договор не подписан уже " + hours + " ч", "system");
                sent++;
            }
        }
        return sent;
    }

    static String message(Due d, long hours) {
        String opened = "VIEWED".equals(d.status()) ? "The student opened it but has not signed." : "The student has not opened it yet.";
        String again = d.count() > 0 ? " (reminder " + (d.count() + 1) + ")" : "";
        return "⏰ <b>Agreement not signed</b>" + again + "\n"
                + TelegramNotificationService.escapeHtml(d.studentName()) + ", "
                + TelegramNotificationService.escapeHtml(d.courseName()) + ", starts " + d.startDate() + "\n"
                + "Sent " + hours + " hours ago. " + opened;
    }
}
