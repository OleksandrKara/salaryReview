package com.salonreview.sms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.salonreview.domain.Business;
import com.salonreview.domain.BusinessPromoConfig;
import com.salonreview.repo.BusinessPromoConfigRepository;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.square.RebookingDiscountOverageService;
import com.salonreview.telegram.TelegramNotificationService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** The paid-promo message: who, who did the work, what the discount was, links, and the check. */
@SpringBootTest
@Transactional
class PromoPaymentAlertServiceTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private BusinessPromoConfigRepository promos;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RebookingDiscountOverageService overage;

    private TelegramNotificationService telegram;
    private PromoPaymentAlertService service;
    private long b;

    private static final String TEN = "[{\"name\":\"Same-Day Rebooking Auto-Discount\",\"appliedMoney\":10.00}]";

    @BeforeEach
    void fixture() {
        b = businesses.saveAndFlush(Business.builder().name("Paid promo test").shortCode("ppt-" + UUID.randomUUID()).timezone("America/Los_Angeles").active(true).build()).getId();
        promos.saveAndFlush(BusinessPromoConfig.builder().businessId(b).promoCode("REBOOK10").discountCents(1000).minSpendCents(9900).build());
        jdbc.update("INSERT INTO square_customer (business_id, square_customer_id, given_name, family_name, phone_number) VALUES (?, 'C1', 'Ina', 'Kovalenko', '+18585550100')", b);
        long provider = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('S', 'Susan Alieva', ?, '1099') RETURNING id", Long.class, b);
        jdbc.update("INSERT INTO provider_square_member (provider_id, square_team_member_id) VALUES (?, 'TM-S')", provider);
        telegram = mock(TelegramNotificationService.class);
        when(telegram.sendPlainText(anyLong(), anyString())).thenReturn(true);
        when(telegram.leadLinkForPhone("+18585550100", b)).thenReturn("https://salon.example/admin/leads/open?phone=%2B18585550100&business=" + b);
        service = new PromoPaymentAlertService(jdbc, telegram, overage, Clock.systemUTC());
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) VALUES (?, ?, 'C1', 'ACCEPTED', ?, 'x', ?::jsonb)",
                b, "BK-" + UUID.randomUUID(), Timestamp.from(Instant.now().minusSeconds(900)), "[{\"teamMemberId\":\"TM-S\",\"durationMinutes\":120}]");
    }

    private void order(String id, long minutesAgo, String discounts) {
        Instant closed = Instant.now().minusSeconds(minutesAgo * 60);
        jdbc.update("INSERT INTO square_order (business_id, square_order_id, square_customer_id, state, closed_at, created_at, discounts_json, line_items_json) "
                + "VALUES (?, ?, 'C1', 'COMPLETED', ?, ?, ?::jsonb, ?::jsonb)", b, id, Timestamp.from(closed), Timestamp.from(closed), discounts,
                "[{\"name\":\"Russian Gel-Overlay Manicure\",\"grossSalesMoney\":109.00}]");
    }

    @Test
    @DisplayName("a paid order with the $10 discount: client, technician, services, who added it, links and a green check, once")
    void okOrderMessage() {
        order("O1", 2, TEN);
        assertThat(service.run()).isEqualTo(1);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendPlainText(eq(b), text.capture());
        assertThat(text.getValue()).contains("Paid with a promo discount").contains("Ina K., work by Susan").contains("Russian Gel-Overlay Manicure")
                .contains("Discount: $10.00").contains("added at checkout by a person").contains("✅ $10.00 once, as expected")
                .contains("CRM: https://salon.example/admin/leads/open?phone=").contains("Square: https://app.squareup.com/dashboard/customers/directory/customer/C1");
        assertThat(service.run()).isZero();
        verify(telegram, times(1)).sendPlainText(eq(b), anyString());
    }

    @Test
    @DisplayName("an order our system put the discount on says so")
    void bySystem() {
        order("O2", 2, TEN);
        jdbc.update("INSERT INTO promo_order_discount_log (business_id, order_id, customer_id, promo_code, visit_day, subtotal_cents, discount_cents, action) "
                + "VALUES (?, 'O2', 'C1', 'REBOOK10', current_date, 10900, 1000, 'APPLIED')", b);
        service.run();
        verify(telegram).sendPlainText(eq(b), contains("added by the system"));
    }

    @Test
    @DisplayName("a second order the same day with another $10 is marked too high, and the separate overage alert is not repeated")
    void secondTicketIsFlagged() {
        order("MANI", 40, TEN);
        order("PEDI", 3, TEN);
        service.run();
        verify(telegram).sendPlainText(eq(b), contains("⚠️ Too high: $20.00 off for this client today, should be $10.00"));
        assertThat(overage.candidates().stream().filter(c -> c.businessId() == b)).isEmpty();
    }

    @Test
    @DisplayName("a failed send is retried on the next run, and old orders are not announced")
    void retryAndWindow() {
        order("OLD", 600, TEN);
        order("O3", 2, TEN);
        when(telegram.sendPlainText(anyLong(), anyString())).thenReturn(false, true);
        assertThat(service.run()).isZero();
        assertThat(service.run()).isEqualTo(1);
        verify(telegram, never()).sendPlainText(eq(b), contains("OLD"));
    }
}
