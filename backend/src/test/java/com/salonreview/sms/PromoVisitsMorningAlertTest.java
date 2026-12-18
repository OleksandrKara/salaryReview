package com.salonreview.sms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.telegram.TelegramNotificationService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class PromoVisitsMorningAlertTest {

    private static final String NOTE = "🎁 Same-day rebooking promo — the $10 discount auto-applies at checkout (min. $99 order).";
    private static final Clock MORNING = Clock.fixed(Instant.parse("2026-12-18T16:00:00Z"), ZoneId.of("UTC")); // 8:00 Pacific

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    private long b;
    private PromoOrderDiscountService orders;

    @BeforeEach
    void fixture() {
        b = businesses.saveAndFlush(Business.builder().name("Morning test").shortCode("mt-" + UUID.randomUUID()).timezone("America/Los_Angeles").active(true).build()).getId();
        orders = mock(PromoOrderDiscountService.class);
        when(orders.businesses()).thenReturn(Set.of(b));
        jdbc.update("INSERT INTO square_customer (business_id, square_customer_id, given_name, family_name) VALUES (?, 'C1', 'Meagan', 'Nunez')", b);
        long provider = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('O', 'Olesya Petrova', ?, 'W2') RETURNING id", Long.class, b);
        jdbc.update("INSERT INTO provider_square_member (provider_id, square_team_member_id) VALUES (?, 'TM-O')", provider);
    }

    private void booking(String customer, String note, String start, String status) {
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)", b, "BK-" + UUID.randomUUID(), customer, status, java.sql.Timestamp.from(Instant.parse(start)), note,
                "[{\"teamMemberId\":\"TM-O\",\"durationMinutes\":120,\"serviceVariationId\":\"SV\"}]");
    }

    @Test
    @DisplayName("lists today's promo visits with time, client initial and artist, and says to add it by hand while not live")
    void listsToday() {
        when(orders.mode()).thenReturn(PromoOrderDiscountService.Mode.SHADOW);
        booking("C1", NOTE, "2026-12-18T22:00:00Z", "ACCEPTED");
        booking("C1", NOTE, "2026-12-18T23:30:00Z", "CANCELLED_BY_CUSTOMER");
        booking("C1", NOTE, "2026-12-19T22:00:00Z", "ACCEPTED");
        booking("C1", null, "2026-12-18T20:00:00Z", "ACCEPTED");
        String text = new PromoVisitsMorningAlert(jdbc, orders, mock(TelegramNotificationService.class), MORNING).message(b);
        assertThat(text).contains("Promo visits today").contains("2:00 PM  Meagan N., Olesya  ($10)").contains("by hand, ONCE")
                .doesNotContain("3:30 PM").doesNotContain("12:00 PM");
    }

    @Test
    @DisplayName("live mode says the discount is added by itself; no promo visits today: no message")
    void liveAndEmpty() {
        when(orders.mode()).thenReturn(PromoOrderDiscountService.Mode.LIVE);
        PromoVisitsMorningAlert alert = new PromoVisitsMorningAlert(jdbc, orders, mock(TelegramNotificationService.class), MORNING);
        assertThat(alert.message(b)).isNull();
        booking("C1", NOTE, "2026-12-18T22:00:00Z", "ACCEPTED");
        assertThat(alert.message(b)).contains("added to the order by itself");
    }

    @Test
    @DisplayName("the job firing twice the same day sends the list once; a failed send can be tried again")
    void sendsOncePerDay() {
        TelegramNotificationService telegram = mock(TelegramNotificationService.class);
        when(orders.mode()).thenReturn(PromoOrderDiscountService.Mode.LIVE);
        booking("C1", NOTE, "2026-12-18T22:00:00Z", "ACCEPTED");
        when(telegram.sendPlainText(org.mockito.ArgumentMatchers.eq(b), org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        PromoVisitsMorningAlert alert = new PromoVisitsMorningAlert(jdbc, orders, telegram, MORNING);
        alert.send();
        alert.send();
        org.mockito.Mockito.verify(telegram, org.mockito.Mockito.times(1)).sendPlainText(org.mockito.ArgumentMatchers.eq(b), org.mockito.ArgumentMatchers.anyString());
        jdbc.update("DELETE FROM promo_morning_alert_sent");
        when(telegram.sendPlainText(org.mockito.ArgumentMatchers.eq(b), org.mockito.ArgumentMatchers.anyString())).thenReturn(false, true);
        alert.send();
        alert.send();
        org.mockito.Mockito.verify(telegram, org.mockito.Mockito.times(3)).sendPlainText(org.mockito.ArgumentMatchers.eq(b), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("each visit carries a link to the client's lead card in the CRM and to the Square profile")
    void visitsCarryLinks() {
        when(orders.mode()).thenReturn(PromoOrderDiscountService.Mode.LIVE);
        jdbc.update("UPDATE square_customer SET phone_number = '+16195550100' WHERE business_id = ? AND square_customer_id = 'C1'", b);
        booking("C1", NOTE, "2026-12-18T22:00:00Z", "ACCEPTED");
        TelegramNotificationService telegram = mock(TelegramNotificationService.class);
        when(telegram.leadLinkForPhone("+16195550100", b)).thenReturn("https://salon.example/admin/leads/open?phone=%2B16195550100&business=" + b);
        String text = new PromoVisitsMorningAlert(jdbc, orders, telegram, MORNING).message(b);
        assertThat(text).contains("CRM: https://salon.example/admin/leads/open?phone=").contains("Square: https://app.squareup.com/dashboard/customers/directory/customer/C1");
        // no phone, no CRM line; the Square line stays
        String noPhone = new PromoVisitsMorningAlert(jdbc, orders, mock(TelegramNotificationService.class), MORNING).message(b);
        assertThat(noPhone).doesNotContain("CRM:").contains("Square: https://app.squareup.com");
    }
}
