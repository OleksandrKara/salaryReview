package com.salonreview.square;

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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.telegram.TelegramNotificationService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** Square refunds are stored, announced once with who/what/who did the work, and old ones stay quiet. */
@SpringBootTest
@Transactional
class SquareRefundServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private SquareClient square;
    private TelegramNotificationService telegram;
    private SquareRefundService service;
    private long b;

    private static JsonNode refund(String id, long cents, Instant at) throws Exception {
        return JSON.readTree("{\"id\":\"" + id + "\",\"payment_id\":\"PAY-" + id + "\",\"order_id\":\"RO-" + id + "\",\"status\":\"COMPLETED\","
                + "\"reason\":\"Returned goods\",\"created_at\":\"" + at + "\",\"amount_money\":{\"amount\":" + cents + ",\"currency\":\"USD\"}}");
    }

    @BeforeEach
    void fixture() throws Exception {
        b = businesses.saveAndFlush(Business.builder().name("Refund test").shortCode("rt-" + UUID.randomUUID()).timezone("America/Los_Angeles").active(true).build()).getId();
        jdbc.update("INSERT INTO square_customer (business_id, square_customer_id, given_name, family_name, phone_number) VALUES (?, 'C1', 'Chiara', 'Gomez', '+18583424174')", b);
        long provider = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('S', 'Susan Alieva', ?, '1099') RETURNING id", Long.class, b);
        jdbc.update("INSERT INTO provider_square_member (provider_id, square_team_member_id) VALUES (?, 'TM-S')", provider);
        Instant visit = Instant.now().minusSeconds(3600 * 5);
        jdbc.update("INSERT INTO square_order (business_id, square_order_id, square_customer_id, state, closed_at, created_at, line_items_json) VALUES (?, 'ORIG', 'C1', 'COMPLETED', ?, ?, ?::jsonb)",
                b, Timestamp.from(visit), Timestamp.from(visit), "[{\"name\":\"Russian Gel-Overlay Manicure\",\"totalMoney\":109.00},{\"name\":\"Design\",\"totalMoney\":40.00}]");
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) VALUES (?, ?, 'C1', 'ACCEPTED', ?, 'x', ?::jsonb)",
                b, "BK-" + UUID.randomUUID(), Timestamp.from(visit.minusSeconds(600)), "[{\"teamMemberId\":\"TM-S\",\"durationMinutes\":120}]");
        square = mock(SquareClient.class);
        when(square.paymentRaw(anyString())).thenReturn(Optional.of(JSON.readTree("{\"order_id\":\"ORIG\",\"customer_id\":\"C1\"}")));
        SquareClientProvider squares = mock(SquareClientProvider.class);
        when(squares.forBusiness(b)).thenReturn(square);
        telegram = mock(TelegramNotificationService.class);
        when(telegram.sendPlainText(anyLong(), anyString())).thenReturn(true);
        when(telegram.leadLinkForPhone("+18583424174", b)).thenReturn("https://salon.example/admin/leads/open?phone=x");
        service = new SquareRefundService(jdbc, squares, telegram, "https://salon.example");
    }

    @Test
    @DisplayName("a new refund is stored and announced once: client, amount, original visit, who did the work, reason, links")
    void announcesOnce() throws Exception {
        when(square.refundsSince(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(refund("R1", 14900, Instant.now().minusSeconds(120))));
        assertThat(service.sync(b)).isEqualTo(1);
        verify(telegram).sendPlainText(eq(b), contains("↩️ Refund issued"));
        verify(telegram).sendPlainText(eq(b), contains("Chiara G.  $149.00 (full refund of $149.00)"));
        verify(telegram).sendPlainText(eq(b), contains("Russian Gel-Overlay Manicure + Design"));
        verify(telegram).sendPlainText(eq(b), contains("Work by: Susan"));
        verify(telegram).sendPlainText(eq(b), contains("Reason: Returned goods"));
        verify(telegram).sendPlainText(eq(b), contains("CRM: https://salon.example/admin/leads/open"));
        verify(telegram).sendPlainText(eq(b), contains("Square: https://app.squareup.com/dashboard/customers/directory/customer/C1"));
        assertThat(service.sync(b)).isZero();
        verify(telegram, times(1)).sendPlainText(eq(b), anyString());
        assertThat(jdbc.queryForObject("SELECT original_order_id || ' ' || amount_cents FROM square_refund WHERE business_id = ?", String.class, b)).isEqualTo("ORIG 14900");
    }

    @Test
    @DisplayName("old refunds (the back-fill) are stored but not announced, and a failed send is retried")
    void oldQuietAndRetry() throws Exception {
        when(square.refundsSince(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(refund("OLD", 5000, Instant.now().minusSeconds(3600 * 24 * 40)),
                refund("R2", 3000, Instant.now().minusSeconds(60))));
        when(telegram.sendPlainText(anyLong(), anyString())).thenReturn(false, true);
        assertThat(service.sync(b)).isEqualTo(2);
        verify(telegram, times(1)).sendPlainText(eq(b), contains("$30.00"));
        service.sync(b);
        verify(telegram, times(2)).sendPlainText(eq(b), contains("$30.00"));
        verify(telegram, never()).sendPlainText(eq(b), contains("$50.00"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM square_refund WHERE business_id = ?", Integer.class, b)).isEqualTo(2);
    }
}
