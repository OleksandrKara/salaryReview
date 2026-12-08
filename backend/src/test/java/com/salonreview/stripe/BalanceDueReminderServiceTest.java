package com.salonreview.stripe;

import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.telegram.TelegramNotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Telegram reminder before a balance falls due and no invoice exists; real Postgres, rolled back. */
@SpringBootTest
@Transactional
class BalanceDueReminderServiceTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private TelegramNotificationService telegram;
    private long b;
    private long lead;
    private long agreement;

    private BalanceDueReminderService at(String isoDay) {
        return new BalanceDueReminderService(jdbc, telegram, Clock.fixed(Instant.parse(isoDay + "T20:00:00Z"), ZoneOffset.UTC), "https://crm.test");
    }

    @BeforeEach
    void setUp() {
        b = businesses.save(Business.builder().name("Balance").shortCode("bd-" + System.nanoTime()).timezone("America/Los_Angeles").active(true).build()).getId();
        jdbc.update("INSERT INTO stripe_connection (business_id, active_mode) VALUES (?, 'TEST')", b);
        lead = jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, email, outcome) VALUES (?, 'Academy', 'Other', 'lilly@example.com', 'MATCHED') RETURNING id", Long.class, b);
        agreement = jdbc.queryForObject("""
                INSERT INTO agreements (business_id, lead_id, status, student_name, student_email, certificate_name, course_name, course_slug,
                    start_date, tuition, deposit, balance_due_date, webhook_token, created_at, last_status_at)
                VALUES (?, ?, 'SIGNED', 'Lilly Fake', 'lilly@example.com', 'Lilly Fake', 'Brows Basic', 'brows', '2027-01-25', 2470, 1000,
                    '2027-01-11', ?, '2026-12-07T18:00:00Z', '2026-12-07T18:00:00Z') RETURNING id
                """, Long.class, b, lead, "tok-" + System.nanoTime());
        telegram = mock(TelegramNotificationService.class);
        when(telegram.sendHtmlAlert(anyLong(), anyString(), anyString(), anyString())).thenReturn(true);
    }

    @Test
    @DisplayName("nothing before the window; 3 days before the due date a reminder with a button to the lead; the same stage never twice")
    void firstReminderThreeDaysBefore() {
        assertThat(at("2027-01-07").remind(b)).isZero(); // 4 days before
        assertThat(at("2027-01-08").remind(b)).isEqualTo(1); // 3 days before

        var html = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendHtmlAlert(eq(b), html.capture(), eq("Open lead"), eq("https://crm.test/admin/leads/" + lead + "?business=" + b));
        assertThat(html.getValue()).contains("coming due", "Lilly Fake", "Brows Basic", "starts 2027-01-25", "$1,470", "due in 3 days", "No balance invoice yet");
        assertThat(jdbc.queryForObject("SELECT text FROM lead_events WHERE lead_id = ? AND type = 'PAYMENT'", String.class, lead))
                .isEqualTo("Telegram reminder: balance $1,470 due 2027-01-11, no invoice yet");
        assertThat(at("2027-01-09").remind(b)).isZero();
    }

    @Test
    @DisplayName("a second reminder on the due date when there is still no invoice, then silence")
    void secondOnTheDueDate() {
        assertThat(at("2027-01-08").remind(b)).isEqualTo(1);
        assertThat(at("2027-01-11").remind(b)).isEqualTo(1);
        var html = ArgumentCaptor.forClass(String.class);
        verify(telegram, org.mockito.Mockito.times(2)).sendHtmlAlert(eq(b), html.capture(), anyString(), anyString());
        assertThat(html.getAllValues().get(1)).contains("Balance is due", "due today");
        assertThat(at("2027-01-12").remind(b)).isZero();
    }

    @Test
    @DisplayName("an open or paid balance invoice, or a payment that already covers the balance, means no reminder")
    void alreadyHandled() {
        long invoice = jdbc.queryForObject("""
                INSERT INTO stripe_invoice (business_id, lead_id, agreement_id, request_id, livemode, kind, status, student_name, student_email,
                    course_name, amount_cents, payment_methods, due_date, created_by, created_at)
                VALUES (?, ?, ?, 'r1', FALSE, 'BALANCE', 'OPEN', 'Lilly Fake', 'lilly@example.com', 'Brows Basic', 147000, 'card', '2027-01-11', 'x', now())
                RETURNING id
                """, Long.class, b, lead, agreement);
        assertThat(at("2027-01-09").remind(b)).isZero();

        jdbc.update("UPDATE stripe_invoice SET status = 'VOID' WHERE id = ?", invoice);
        // a deposit paid after the agreement does not cover the balance
        jdbc.update("INSERT INTO stripe_payment_seen (business_id, stripe_id, lead_id, livemode, amount_cents, refunded_cents, currency, description, paid_at) "
                + "VALUES (?, 'pi_dep', ?, TRUE, 100000, 0, 'usd', 'Deposit', '2026-12-08T10:00:00Z')", b, lead);
        assertThat(at("2027-01-09").remind(b)).isEqualTo(1);

        // the balance paid by a payment link covers it for the next agreement stage
        jdbc.update("INSERT INTO stripe_payment_seen (business_id, stripe_id, lead_id, livemode, amount_cents, refunded_cents, currency, description, paid_at) "
                + "VALUES (?, 'pi_bal', ?, TRUE, 147000, 0, 'usd', 'Balance', '2027-01-10T10:00:00Z')", b, lead);
        assertThat(at("2027-01-11").remind(b)).isZero();
    }

    @Test
    @DisplayName("unsigned agreements, courses already started and a switched-off reminder are never reminded; the days are editable")
    void conditionsAndSettings() {
        jdbc.update("UPDATE agreements SET status = 'SENT' WHERE id = ?", agreement);
        assertThat(at("2027-01-09").remind(b)).isZero();
        jdbc.update("UPDATE agreements SET status = 'SIGNED' WHERE id = ?", agreement);

        assertThat(at("2027-01-26").remind(b)).isZero(); // the course started on the 25th

        var service = at("2027-01-05");
        assertThat(service.remind(b)).isZero();
        service.save(b, new BalanceDueReminderService.Settings(true, 7)); // 6 days before the due date: inside a 7 day window
        assertThat(service.remind(b)).isEqualTo(1);

        jdbc.update("UPDATE agreements SET balance_reminder_stage = 0 WHERE id = ?", agreement);
        service.save(b, new BalanceDueReminderService.Settings(false, 7));
        assertThat(service.remind(b)).isZero();
        assertThatThrownBy(() -> service.save(b, new BalanceDueReminderService.Settings(true, 61))).isInstanceOf(ResponseStatusException.class);
        verify(telegram, org.mockito.Mockito.times(1)).sendHtmlAlert(anyLong(), anyString(), anyString(), anyString());
    }
}
