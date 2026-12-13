package com.salonreview.deposit;

import com.salonreview.square.DepositInvoice;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import com.salonreview.telegram.TelegramNotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Tells the staff chat that a deposit is still unpaid when the visit is near: three days before (for an invoice made
 * at least five days ahead) and one day before, see {@link DepositReminderPlan}. It watches every deposit invoice of
 * the location, the ones sent from the app and the ones made by hand in Square, and reads the real status from Square
 * each run, so a paid or cancelled invoice is never reminded. The client gets Square's own reminders separately.
 */
@Service
public class DepositReminderService {

    private static final Logger log = LoggerFactory.getLogger(DepositReminderService.class);
    private static final ZoneId ZONE = ZoneId.of("America/Los_Angeles");
    static final int FIRST_HOUR = 9;
    static final int LAST_HOUR = 20;
    private static final DateTimeFormatter VISIT = DateTimeFormatter.ofPattern("EEE, MMM d 'at' h:mm a", Locale.US);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d", Locale.US);

    private record Row(long id, String customerId, String number, String name, long amountCents, Instant created,
                       Instant appointment, boolean sent3, boolean sent1) {}

    private final JdbcTemplate jdbc;
    private final DepositInvoiceService deposits;
    private final SquareClientProvider squares;
    private final TelegramNotificationService telegram;
    private final Clock clock;
    private final String publicBaseUrl;

    @Autowired
    public DepositReminderService(JdbcTemplate jdbc, DepositInvoiceService deposits, SquareClientProvider squares,
                                  TelegramNotificationService telegram, @Value("${app.public-base-url}") String publicBaseUrl) {
        this(jdbc, deposits, squares, telegram, Clock.systemUTC(), publicBaseUrl);
    }

    DepositReminderService(JdbcTemplate jdbc, DepositInvoiceService deposits, SquareClientProvider squares,
                           TelegramNotificationService telegram, Clock clock, String publicBaseUrl) {
        this.jdbc = jdbc;
        this.deposits = deposits;
        this.squares = squares;
        this.telegram = telegram;
        this.clock = clock;
        this.publicBaseUrl = publicBaseUrl;
    }

    static boolean withinWorkingHours(Instant now) {
        int hour = now.atZone(ZONE).getHour();
        return hour >= FIRST_HOUR && hour <= LAST_HOUR;
    }

    public int remindAll() {
        int sent = 0;
        for (long businessId : deposits.businesses()) {
            try {
                sent += remind(businessId);
            } catch (RuntimeException e) {
                log.warn("Deposit invoice reminders failed for business {} (retried next run): {}", businessId, e.toString());
            }
        }
        return sent;
    }

    int remind(long businessId) {
        Instant now = clock.instant();
        SquareClient square = squares.forBusiness(businessId);
        // Square is the truth for what is paid: read it first, then decide.
        for (DepositInvoice inv : square.recentDepositInvoices()) deposits.upsert(businessId, inv, null, "SQUARE", null, square);
        if (!withinWorkingHours(now)) return 0;
        List<Row> open = jdbc.query("SELECT id, square_customer_id, invoice_number, recipient_name, amount_cents, invoice_created_at, appointment_at, "
                        + "reminded_3d_at IS NOT NULL, reminded_1d_at IS NOT NULL FROM deposit_invoice WHERE business_id = ? "
                        + "AND status IN ('UNPAID', 'PARTIALLY_PAID') AND is_deposit IS TRUE AND square_customer_id IS NOT NULL "
                        + "AND invoice_created_at IS NOT NULL AND invoice_created_at > ?",
                (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getTimestamp(6).toInstant(),
                        rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant(), rs.getBoolean(8), rs.getBoolean(9)),
                businessId, Timestamp.from(now.minus(Duration.ofDays(90))));
        int sent = 0;
        for (Row row : open) {
            Instant appointment = deposits.nextAppointment(businessId, row.customerId());
            if (appointment == null) continue;
            boolean sent3 = row.sent3();
            boolean sent1 = row.sent1();
            if (row.appointment() != null && !row.appointment().equals(appointment)) {
                // The visit moved: the reminders are counted again from the new date.
                sent3 = false;
                sent1 = false;
                jdbc.update("UPDATE deposit_invoice SET reminded_3d_at = NULL, reminded_1d_at = NULL WHERE id = ?", row.id());
            }
            if (!appointment.equals(row.appointment())) {
                jdbc.update("UPDATE deposit_invoice SET appointment_at = ? WHERE id = ?", Timestamp.from(appointment), row.id());
            }
            for (DepositReminderPlan.Kind kind : DepositReminderPlan.due(row.created(), appointment, now, sent3, sent1)) {
                if (telegram.sendHtmlAlert(businessId, message(row, appointment, kind, now), "Open", linkFor(businessId, row.customerId()))) {
                    jdbc.update("UPDATE deposit_invoice SET " + (kind == DepositReminderPlan.Kind.THREE_DAYS ? "reminded_3d_at" : "reminded_1d_at")
                            + " = ? WHERE id = ?", Timestamp.from(now), row.id());
                    sent++;
                }
            }
        }
        return sent;
    }

    private String linkFor(long businessId, String customerId) {
        List<Long> lead = jdbc.queryForList("SELECT id FROM lead_intake WHERE business_id = ? AND square_customer_id = ? ORDER BY id LIMIT 1",
                Long.class, businessId, customerId);
        return publicBaseUrl + (lead.isEmpty() ? "/admin/messages" : "/admin/leads/" + lead.get(0) + "?business=" + businessId);
    }

    String message(Row row, Instant appointment, DepositReminderPlan.Kind kind, Instant now) {
        String when = kind == DepositReminderPlan.Kind.ONE_DAY ? "tomorrow" : "in 3 days";
        String who = row.name() == null ? "A client" : TelegramNotificationService.escapeHtml(row.name());
        return "💳 <b>Deposit not paid</b>\n" + who + ", $" + DepositInvoiceService.cents(row.amountCents()) + ", invoice " + (row.number() == null ? "" : "#" + row.number() + " ")
                + "sent " + DAY.format(row.created().atZone(ZONE)) + ".\n"
                + "Visit " + VISIT.format(appointment.atZone(ZONE)) + " (" + when + "). Call or text the client, or move the visit.";
    }
}
