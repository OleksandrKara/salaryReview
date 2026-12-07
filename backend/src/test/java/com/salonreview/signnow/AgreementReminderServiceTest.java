package com.salonreview.signnow;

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

/** The Telegram reminder for agreements that stay unsigned; real Postgres, rolled back. */
@SpringBootTest
@Transactional
class AgreementReminderServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-10T20:00:00Z");

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private TelegramNotificationService telegram;
    private AgreementReminderService service;
    private long b;
    private long lead;

    @BeforeEach
    void setUp() {
        b = businesses.save(Business.builder().name("Reminders").shortCode("rm-" + System.nanoTime())
                .timezone("America/Los_Angeles").active(true).build()).getId();
        jdbc.update("INSERT INTO signnow_connection (business_id, environment) VALUES (?, 'SANDBOX')", b);
        lead = jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, email, outcome) "
                + "VALUES (?, 'Academy', 'Other', 'fake@example.com', 'MATCHED') RETURNING id", Long.class, b);
        telegram = mock(TelegramNotificationService.class);
        when(telegram.sendHtmlAlert(anyLong(), anyString(), anyString(), anyString())).thenReturn(true);
        service = new AgreementReminderService(jdbc, telegram, Clock.fixed(NOW, ZoneOffset.UTC), "https://crm.test");
    }

    private long agreement(String status, String createdAt) {
        return jdbc.queryForObject("""
                INSERT INTO agreements (business_id, lead_id, status, student_name, student_email, certificate_name, course_name,
                    course_slug, start_date, tuition, deposit, balance_due_date, webhook_token, created_at, last_status_at)
                VALUES (?, ?, ?, 'Jane Fake', 'jane@example.com', 'Jane Fake', 'Brows Basic', ?, '2027-01-25', 2470, 1000,
                    '2027-01-11', ?, ?::timestamptz, ?::timestamptz) RETURNING id
                """, Long.class, b, lead, status, "slug-" + System.nanoTime(), "tok-" + System.nanoTime(), createdAt, createdAt);
    }

    @Test
    @DisplayName("an agreement unsigned for more than 48 hours gets one reminder with a button to the lead; a fresh one does not")
    void remindsAfterTheSetHours() {
        long old = agreement("SENT", "2026-12-08T10:00:00Z");   // 58 hours
        agreement("SENT", "2026-12-09T10:00:00Z");              // 34 hours

        assertThat(service.remind(b)).isEqualTo(1);

        var html = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendHtmlAlert(eq(b), html.capture(), eq("Open lead"), eq("https://crm.test/admin/leads/" + lead + "?business=" + b));
        assertThat(html.getValue()).contains("Agreement not signed", "Jane Fake", "Brows Basic", "58 hours", "has not opened");
        assertThat(jdbc.queryForObject("SELECT reminder_count FROM agreements WHERE id = ?", Integer.class, old)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lead_events WHERE lead_id = ? AND type = 'CONTRACT'", Integer.class, lead)).isEqualTo(1);
        // Once: the next run sends nothing more.
        assertThat(service.remind(b)).isZero();
    }

    @Test
    @DisplayName("signed, revoked and declined agreements are never reminded")
    void onlyOpenAgreements() {
        agreement("SIGNED", "2026-12-01T10:00:00Z");
        agreement("VOIDED", "2026-12-01T10:00:00Z");
        agreement("DECLINED", "2026-12-01T10:00:00Z");

        assertThat(service.remind(b)).isZero();
        verify(telegram, never()).sendHtmlAlert(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("the hours and the repeat interval are editable; repeat sends again after that many hours")
    void editableAndRepeats() {
        agreement("VIEWED", "2026-12-09T10:00:00Z"); // 34 hours, opened
        assertThat(service.remind(b)).isZero();

        service.save(b, new AgreementReminderService.Settings(true, 24, 12));
        assertThat(service.remind(b)).isEqualTo(1);
        var html = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendHtmlAlert(eq(b), html.capture(), anyString(), anyString());
        assertThat(html.getValue()).contains("opened it but has not signed");

        // Reminded at NOW: 12 hours later it repeats, before that it does not.
        jdbc.update("UPDATE agreements SET reminded_at = ?::timestamptz WHERE lead_id = ?", "2026-12-10T09:00:00Z", lead);
        assertThat(service.remind(b)).isZero();
        jdbc.update("UPDATE agreements SET reminded_at = ?::timestamptz WHERE lead_id = ?", "2026-12-10T08:00:00Z", lead);
        assertThat(service.remind(b)).isEqualTo(1);
    }

    @Test
    @DisplayName("switched off sends nothing; a failed Telegram send is retried; bad numbers are refused")
    void offFailureAndValidation() {
        agreement("SENT", "2026-12-01T10:00:00Z");
        service.save(b, new AgreementReminderService.Settings(false, 48, 0));
        assertThat(service.remindUnsigned()).isZero();

        service.save(b, new AgreementReminderService.Settings(true, 48, 0));
        when(telegram.sendHtmlAlert(anyLong(), anyString(), anyString(), anyString())).thenReturn(false);
        assertThat(service.remind(b)).isZero();
        assertThat(jdbc.queryForObject("SELECT reminder_count FROM agreements WHERE lead_id = ?", Integer.class, lead)).isZero();
        when(telegram.sendHtmlAlert(anyLong(), anyString(), anyString(), anyString())).thenReturn(true);
        assertThat(service.remind(b)).isEqualTo(1);

        assertThatThrownBy(() -> service.save(b, new AgreementReminderService.Settings(true, 0, 0))).isInstanceOf(AgreementException.class);
        assertThatThrownBy(() -> service.save(b, new AgreementReminderService.Settings(true, 48, 721))).isInstanceOf(AgreementException.class);
    }
}
