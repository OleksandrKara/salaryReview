package com.salonreview.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.telegram.TelegramNotificationService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** An invoice that was sent and is still open is flagged to the staff chat after the set hours, in working hours only. */
@SpringBootTest
@Transactional
class StripeReminderServiceTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private TelegramNotificationService telegram;
    private StripeInvoiceService invoices;
    private long b;
    private long lead;
    private long invoiceId;

    private StripeReminderService at(String isoInstant) {
        return new StripeReminderService(jdbc, invoices, telegram, Clock.fixed(Instant.parse(isoInstant), ZoneOffset.UTC), "https://crm.test");
    }

    @BeforeEach
    void fixture() {
        b = businesses.saveAndFlush(Business.builder().name("Reminder test").shortCode("rem-" + UUID.randomUUID())
                .timezone("America/Los_Angeles").active(true).build()).getId();
        jdbc.update("INSERT INTO stripe_connection (business_id, unpaid_reminder_enabled, unpaid_reminder_hours, unpaid_reminder_repeat_hours) "
                + "VALUES (?, true, 48, 48)", b);
        lead = jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, email, outcome) VALUES (?, 'Academy', 'Other', "
                + "'lilly@example.com', 'MATCHED') RETURNING id", Long.class, b);
        // sent 2026-12-10 10:00 Pacific, due in three days
        invoiceId = jdbc.queryForObject("INSERT INTO stripe_invoice (business_id, lead_id, request_id, livemode, kind, status, student_name, "
                + "student_email, course_name, amount_cents, payment_methods, due_date, sent_at, created_by, created_at) VALUES (?, ?, ?, true, 'DEPOSIT', 'OPEN', "
                + "'Lilly C', 'lilly@example.com', 'Basic', 100000, 'card', '2026-12-13', '2026-12-10T18:00:00Z', 'mgr', now()) RETURNING id",
                Long.class, b, lead, "req-" + UUID.randomUUID());
        telegram = mock(TelegramNotificationService.class);
        when(telegram.sendHtmlAlert(eq(b), anyString(), anyString(), anyString())).thenReturn(true);
        invoices = mock(StripeInvoiceService.class);
        StripeInvoiceService.Invoice open = mock(StripeInvoiceService.Invoice.class);
        when(open.status()).thenReturn("OPEN");
        when(invoices.refresh(eq(b), eq(lead), eq(invoiceId))).thenReturn(open);
    }

    @Test
    @DisplayName("working hours are 9:00 to 20:59 Pacific")
    void workingHours() {
        assertThat(StripeReminderService.withinWorkingHours(Instant.parse("2026-12-12T16:59:00Z"))).isFalse(); // 8:59
        assertThat(StripeReminderService.withinWorkingHours(Instant.parse("2026-12-12T17:00:00Z"))).isTrue();  // 9:00
        assertThat(StripeReminderService.withinWorkingHours(Instant.parse("2026-12-13T04:59:00Z"))).isTrue();  // 20:59
        assertThat(StripeReminderService.withinWorkingHours(Instant.parse("2026-12-13T05:00:00Z"))).isFalse(); // 21:00
    }

    @Test
    @DisplayName("not yet 48 hours: nothing; at 48 hours in the day: one reminder; then every 48 hours")
    void timing() {
        assertThat(at("2026-12-12T17:00:00Z").remind(b)).isZero(); // 47 h
        assertThat(at("2026-12-12T19:00:00Z").remind(b)).isEqualTo(1); // 49 h, 11:00 Pacific
        assertThat(at("2026-12-12T20:00:00Z").remind(b)).isZero(); // already reminded
        assertThat(at("2026-12-14T20:30:00Z").remind(b)).isEqualTo(1); // 48 h after the first
        assertThat(jdbc.queryForObject("SELECT reminder_count FROM stripe_invoice WHERE id = ?", Integer.class, invoiceId)).isEqualTo(2);
    }

    @Test
    @DisplayName("a reminder that falls due at night waits for the morning")
    void nightWaits() {
        assertThat(at("2026-12-13T08:00:00Z").remind(b)).isZero(); // 00:00 Pacific, 62 h after the send
        verify(telegram, never()).sendHtmlAlert(any(), anyString(), anyString(), anyString());
        assertThat(at("2026-12-13T17:30:00Z").remind(b)).isEqualTo(1); // 9:30 Pacific
    }

    @Test
    @DisplayName("an invoice paid in the meantime is not reminded")
    void paidIsSkipped() {
        StripeInvoiceService.Invoice paid = mock(StripeInvoiceService.Invoice.class);
        when(paid.status()).thenReturn("PAID");
        when(invoices.refresh(eq(b), eq(lead), eq(invoiceId))).thenReturn(paid);
        assertThat(at("2026-12-12T19:00:00Z").remind(b)).isZero();
    }
}
