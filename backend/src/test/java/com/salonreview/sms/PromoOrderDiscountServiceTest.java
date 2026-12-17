package com.salonreview.sms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.domain.Business;
import com.salonreview.domain.BusinessPromoConfig;
import com.salonreview.repo.BusinessPromoConfigRepository;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** One promo discount per order, whatever the lines are: decided from the order, the client's promo visit and the minimum. */
@SpringBootTest
@Transactional
class PromoOrderDiscountServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOON = Instant.parse("2026-12-18T20:00:00Z"); // Fri Dec 18, 12:00 Pacific
    private static final String NOTE = "🎁 Same-day rebooking promo — the $10 discount auto-applies at checkout (min. $99 order).";

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private SquareClient square;
    private SquareClientProvider squares;
    private BusinessPromoConfigRepository configs;
    private long b;

    private static JsonNode order(String state, String customer, int version, String discounts, long... lines) throws Exception {
        StringBuilder li = new StringBuilder();
        for (long l : lines) li.append(li.length() == 0 ? "" : ",").append("{\"name\":\"x\",\"gross_sales_money\":{\"amount\":").append(l).append("}}");
        return JSON.readTree("{\"id\":\"ORD\",\"state\":\"" + state + "\",\"version\":" + version + (customer == null ? "" : ",\"customer_id\":\"" + customer + "\"")
                + ",\"discounts\":" + discounts + ",\"line_items\":[" + li + "]}");
    }

    private PromoOrderDiscountService service(PromoOrderDiscountService.Mode mode) {
        return new PromoOrderDiscountService(jdbc, squares, configs, Clock.fixed(NOON, ZoneId.of("UTC")), mode, Set.of(b));
    }

    private void visit(String customer, String note, String status, String startUtc) {
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) "
                + "VALUES (?, ?, ?, ?, ?, ?, '[]'::jsonb)", b, "BK-" + UUID.randomUUID(), customer, status, java.sql.Timestamp.from(Instant.parse(startUtc)), note);
    }

    @BeforeEach
    void fixture() {
        b = businesses.saveAndFlush(Business.builder().name("Promo order test").shortCode("pot-" + UUID.randomUUID())
                .timezone("America/Los_Angeles").active(true).build()).getId();
        square = mock(SquareClient.class);
        squares = mock(SquareClientProvider.class);
        when(squares.forBusiness(b)).thenReturn(square);
        configs = mock(BusinessPromoConfigRepository.class);
        BusinessPromoConfig rebook = BusinessPromoConfig.builder().businessId(b).promoCode("REBOOK10").discountCents(1000).minSpendCents(9900)
                .squareDiscountCatalogId("DISC10").build();
        BusinessPromoConfig winback = BusinessPromoConfig.builder().businessId(b).promoCode("WINBACK5").discountCents(500).minSpendCents(9900)
                .squareDiscountCatalogId("DISC5").build();
        when(configs.findByBusinessIdAndPromoCode(b, "REBOOK10")).thenReturn(Optional.of(rebook));
        when(configs.findByBusinessIdAndPromoCode(b, "WINBACK5")).thenReturn(Optional.of(winback));
        visit("C1", NOTE, "ACCEPTED", "2026-12-18T22:00:00Z"); // today 2 PM
    }

    private void stub(JsonNode o) {
        when(square.orderRaw("ORD")).thenReturn(Optional.of(o));
    }

    @Test
    @DisplayName("live: a $99 service with two extensions gets ONE order-level discount")
    void liveAppliesOnce() throws Exception {
        stub(order("OPEN", "C1", 3, "[]", 9900, 1500, 1500));
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isEqualTo("APPLIED");
        verify(square).addOrderDiscount("ORD", 3, "DISC10", "promo-ORD");
        // the webhook for our own update: the discount is there now, nothing more happens
        stub(order("OPEN", "C1", 4, "[{\"uid\":\"d1\",\"catalog_object_id\":\"DISC10\",\"scope\":\"ORDER\"}]", 9900, 1500, 1500));
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isNull();
        verify(square, times(1)).addOrderDiscount(anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    @DisplayName("shadow: decides and records what it would do, changes nothing in Square, and says it once per order")
    void shadowOnlyRecords() throws Exception {
        stub(order("OPEN", "C1", 3, "[]", 9900, 1500));
        assertThat(service(PromoOrderDiscountService.Mode.SHADOW).handle(b, "ORD")).isEqualTo("WOULD_APPLY");
        assertThat(service(PromoOrderDiscountService.Mode.SHADOW).handle(b, "ORD")).isNull();
        verify(square, never()).addOrderDiscount(anyString(), anyInt(), anyString(), anyString());
        assertThat(jdbc.queryForObject("SELECT action || ' ' || subtotal_cents || ' ' || discount_cents FROM promo_order_discount_log WHERE order_id = 'ORD'", String.class))
                .isEqualTo("WOULD_APPLY 11400 1000");
    }

    @Test
    @DisplayName("below the minimum, then lines added: the discount comes when the subtotal reaches $99")
    void waitsForTheMinimum() throws Exception {
        stub(order("OPEN", "C1", 1, "[]", 7500));
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isNull();
        stub(order("OPEN", "C1", 2, "[]", 7500, 2000, 2000));
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isEqualTo("APPLIED");
        verify(square).addOrderDiscount("ORD", 2, "DISC10", "promo-ORD");
    }

    @Test
    @DisplayName("nothing for: a closed order, no client, any existing discount, a client without a promo visit today")
    void notOurOrders() throws Exception {
        PromoOrderDiscountService live = service(PromoOrderDiscountService.Mode.LIVE);
        stub(order("COMPLETED", "C1", 5, "[]", 9900));
        assertThat(live.handle(b, "ORD")).isNull();
        stub(order("OPEN", null, 5, "[]", 9900));
        assertThat(live.handle(b, "ORD")).isNull();
        stub(order("OPEN", "C1", 5, "[{\"uid\":\"m1\",\"name\":\"Same day rebooking discount\",\"scope\":\"ORDER\"}]", 9900));
        assertThat(live.handle(b, "ORD")).isNull();
        stub(order("OPEN", "OTHER", 5, "[]", 9900));
        assertThat(live.handle(b, "ORD")).isNull();
        verify(square, never()).addOrderDiscount(anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    @DisplayName("a visit with 'promo NOT applied', cancelled, or on another day does not qualify")
    void visitMustQualify() throws Exception {
        jdbc.update("DELETE FROM square_booking WHERE business_id = ?", b);
        visit("C1", "Promo NOT applied: this client already has the discount on another appointment the same day (once per visit day).", "ACCEPTED", "2026-12-18T22:00:00Z");
        visit("C1", NOTE, "CANCELLED_BY_CUSTOMER", "2026-12-18T23:00:00Z");
        visit("C1", NOTE, "ACCEPTED", "2026-12-22T22:00:00Z");
        stub(order("OPEN", "C1", 1, "[]", 9900));
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isNull();
    }

    @Test
    @DisplayName("a second order of the same client the same day gets nothing: once per visit day")
    void oncePerDay() throws Exception {
        stub(order("OPEN", "C1", 1, "[]", 9900));
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isEqualTo("APPLIED");
        when(square.orderRaw("ORD2")).thenReturn(Optional.of(order("OPEN", "C1", 1, "[]", 12000)));
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD2")).isNull();
    }

    @Test
    @DisplayName("a manicure paid with a cashier's own discount, then a pedicure ticket the same day: the second gets nothing")
    void cashierDiscountOnAnotherOrderCounts() throws Exception {
        jdbc.update("INSERT INTO square_order (business_id, square_order_id, square_customer_id, state, closed_at, created_at, discounts_json) "
                + "VALUES (?, 'EARLIER', 'C1', 'COMPLETED', ?, ?, ?::jsonb)", b, java.sql.Timestamp.from(NOON.minusSeconds(3600)),
                java.sql.Timestamp.from(NOON.minusSeconds(7200)), "[{\"name\":\"Same day rebooking discount\",\"appliedMoney\":10.00}]");
        stub(order("OPEN", "C1", 1, "[]", 10400));
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isNull();
        verify(square, never()).addOrderDiscount(anyString(), anyInt(), anyString(), anyString());
        // an earlier order that carried some other discount does not block it
        jdbc.update("UPDATE square_order SET discounts_json = '[{\"name\":\"Birthday\",\"appliedMoney\":5.00}]'::jsonb WHERE square_order_id = 'EARLIER'");
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isEqualTo("APPLIED");
    }

    @Test
    @DisplayName("a win-back visit takes the $5 discount")
    void winback() throws Exception {
        jdbc.update("DELETE FROM square_booking WHERE business_id = ?", b);
        visit("C1", "🎁 Win-back promo — the $5 discount auto-applies at checkout (min. $99 order).", "ACCEPTED", "2026-12-18T22:00:00Z");
        stub(order("OPEN", "C1", 1, "[]", 9900));
        service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD");
        verify(square).addOrderDiscount("ORD", 1, "DISC5", "promo-ORD");
    }

    @Test
    @DisplayName("when the cashier changed the order meanwhile, it reads again and retries once; if a discount appeared meanwhile it stops")
    void versionConflict() throws Exception {
        stub(order("OPEN", "C1", 1, "[]", 9900));
        doThrow(new IllegalStateException("version")).doNothing().when(square).addOrderDiscount(eq("ORD"), anyInt(), anyString(), anyString());
        when(square.orderRaw("ORD")).thenReturn(Optional.of(order("OPEN", "C1", 1, "[]", 9900)), Optional.of(order("OPEN", "C1", 2, "[]", 9900, 1500)));
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isEqualTo("APPLIED");
        verify(square).addOrderDiscount("ORD", 2, "DISC10", "promo-ORD");
    }

    @Test
    @DisplayName("a failure is on record and never thrown into the webhook")
    void failureIsRecorded() throws Exception {
        when(square.orderRaw("ORD")).thenReturn(Optional.of(order("OPEN", "C1", 1, "[]", 9900)));
        doThrow(new IllegalStateException("down")).when(square).addOrderDiscount(anyString(), anyInt(), anyString(), anyString());
        assertThat(service(PromoOrderDiscountService.Mode.LIVE).handle(b, "ORD")).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT action FROM promo_order_discount_log WHERE order_id = 'ORD'", String.class)).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("off, or a business that is not listed: nothing")
    void off() throws Exception {
        stub(order("OPEN", "C1", 1, "[]", 9900));
        assertThat(service(PromoOrderDiscountService.Mode.OFF).handle(b, "ORD")).isNull();
        PromoOrderDiscountService other = new PromoOrderDiscountService(jdbc, squares, configs, Clock.fixed(NOON, ZoneId.of("UTC")), PromoOrderDiscountService.Mode.LIVE, Set.of(999L));
        assertThat(other.handle(b, "ORD")).isNull();
        verify(square, never()).orderRaw(anyString());
    }
}
