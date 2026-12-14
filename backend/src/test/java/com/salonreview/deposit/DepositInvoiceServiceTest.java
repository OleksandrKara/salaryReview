package com.salonreview.deposit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.square.DepositInvoice;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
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
import org.springframework.web.server.ResponseStatusException;

/** Sending a PMU deposit as a Square invoice against the test database with a fake Square. */
@SpringBootTest
@Transactional
class DepositInvoiceServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-20T19:00:00Z"); // Sun Dec 20, 11:00 Pacific
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private SquareClient square;
    private SquareClientProvider squares;
    private DepositInvoiceService service;
    private long b;
    private long lead;

    private static DepositInvoice invoice(String id, int version, String status, String createdAt) throws Exception {
        return DepositInvoice.from(JSON.readTree("{\"id\":\"" + id + "\",\"version\":" + version + ",\"order_id\":\"ORD\",\"invoice_number\":\"002070\","
                + "\"status\":\"" + status + "\",\"created_at\":\"" + createdAt + "\",\"public_url\":\"https://pay.test/" + id + "\","
                + "\"payment_requests\":[{\"due_date\":\"2026-12-20\",\"computed_amount_money\":{\"amount\":10000,\"currency\":\"USD\"},"
                + "\"total_completed_amount_money\":{\"amount\":0,\"currency\":\"USD\"}}],"
                + "\"primary_recipient\":{\"customer_id\":\"CUST\",\"given_name\":\"Tiffany\",\"family_name\":\"Stanley\",\"email_address\":\"t@example.com\"}}"));
    }

    private static SquareClient.Customer customer(String email) {
        SquareClient.Customer c = mock(SquareClient.Customer.class);
        when(c.emailAddress()).thenReturn(email);
        when(c.givenName()).thenReturn("Tiffany");
        when(c.familyName()).thenReturn("Stanley");
        return c;
    }

    @BeforeEach
    void fixture() throws Exception {
        b = businesses.saveAndFlush(Business.builder().name("Deposit test").shortCode("dep-" + UUID.randomUUID())
                .timezone("America/Los_Angeles").active(true).build()).getId();
        lead = jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, email, outcome, square_customer_id) VALUES (?, 'Procedure', 'Other', "
                + "'t@example.com', 'MATCHED', 'CUST') RETURNING id", Long.class, b);
        square = mock(SquareClient.class);
        squares = mock(SquareClientProvider.class);
        when(squares.forBusiness(b)).thenReturn(square);
        when(square.depositVariationFor(10000)).thenReturn(Optional.of("VAR"));
        when(square.depositVariationFor(7500)).thenReturn(Optional.empty());
        SquareClient.Customer withEmail = customer("t@example.com");
        when(square.customerById("CUST")).thenReturn(Optional.of(withEmail));
        when(square.depositInvoicesForCustomer("CUST")).thenReturn(List.of());
        when(square.createDepositOrder(eq("CUST"), eq("VAR"), anyLong(), anyString())).thenReturn("ORD");
        when(square.createInvoice(eq("ORD"), eq("CUST"), any(LocalDate.class), anyString())).thenReturn(invoice("inv1", 0, "DRAFT", "2026-12-20T19:00:01Z"));
        when(square.publishInvoice(eq("inv1"), eq(0), anyString())).thenReturn(invoice("inv1", 1, "UNPAID", "2026-12-20T19:00:01Z"));
        service = new DepositInvoiceService(jdbc, squares, Clock.fixed(NOW, ZoneId.of("UTC")), Set.of(b));
    }

    private DepositInvoiceService.Send send(long cents, String request) {
        return new DepositInvoiceService.Send(cents, null, request, false);
    }

    @Test
    @DisplayName("sends the Deposit item at the chosen price as an email invoice due today, and records it")
    void sends() {
        DepositInvoiceService.Invoice done = service.send(b, lead, "CUST", "t@example.com", send(10000, "req-0001-abcd"), "kristina");
        verify(square).createDepositOrder("CUST", "VAR", 10000, "req-0001-abcd-order");
        verify(square).createInvoice("ORD", "CUST", LocalDate.of(2026, 12, 20), "req-0001-abcd-invoice");
        verify(square).publishInvoice("inv1", 0, "req-0001-abcd-publish");
        assertThat(done.status()).isEqualTo("UNPAID");
        assertThat(done.amountCents()).isEqualTo(10000);
        assertThat(done.publicUrl()).isEqualTo("https://pay.test/inv1");
        assertThat(done.origin()).isEqualTo("APP");
        assertThat(jdbc.queryForObject("SELECT text FROM lead_events WHERE lead_id = ? AND type = 'PAYMENT'", String.class, lead))
                .contains("t@example.com").contains("$100");
    }

    @Test
    @DisplayName("the same request is not sent twice")
    void idempotent() {
        DepositInvoiceService.Invoice first = service.send(b, lead, "CUST", "t@example.com", send(10000, "req-0002-abcd"), "kristina");
        DepositInvoiceService.Invoice again = service.send(b, lead, "CUST", "t@example.com", send(10000, "req-0002-abcd"), "kristina");
        assertThat(again.id()).isEqualTo(first.id());
        verify(square, org.mockito.Mockito.times(1)).createDepositOrder(any(), any(), anyLong(), anyString());
    }

    @Test
    @DisplayName("an invoice already waiting for payment needs a confirmation to send another")
    void duplicateNeedsConfirmation() {
        service.send(b, lead, "CUST", "t@example.com", send(10000, "req-0003-abcd"), "kristina");
        assertThatThrownBy(() -> service.send(b, lead, "CUST", "t@example.com", send(10000, "req-0004-abcd"), "kristina"))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("already waiting");
        verify(square, org.mockito.Mockito.times(1)).createDepositOrder(any(), any(), anyLong(), anyString());
    }

    @Test
    @DisplayName("the amount must be between $10 and $1,000; a lead without a Square profile cannot be invoiced")
    void validation() {
        assertThatThrownBy(() -> service.send(b, lead, "CUST", null, send(500, "req-0005-abcd"), "k")).hasMessageContaining("between $10 and $1,000");
        assertThatThrownBy(() -> service.send(b, lead, "CUST", null, send(150000, "req-0006-abcd"), "k")).hasMessageContaining("between $10 and $1,000");
        assertThatThrownBy(() -> service.send(b, lead, null, null, send(10000, "req-0007-abcd"), "k")).hasMessageContaining("no Square profile");
        assertThatThrownBy(() -> service.send(b, lead, "CUST", null, send(10000, "x"), "k")).hasMessageContaining("Open the form again");
        verify(square, never()).createDepositOrder(any(), any(), anyLong(), anyString());
    }

    @Test
    @DisplayName("a business that is not switched on cannot send")
    void notEnabled() {
        DepositInvoiceService off = new DepositInvoiceService(jdbc, squares, Clock.fixed(NOW, ZoneId.of("UTC")), Set.of(999L));
        assertThatThrownBy(() -> off.send(b, lead, "CUST", null, send(10000, "req-0008-abcd"), "k")).hasMessageContaining("not switched on");
    }

    @Test
    @DisplayName("a client with no email in Square gets the typed one saved on the profile; a bad one is refused")
    void emailIsRequired() {
        SquareClient.Customer noEmail = customer(null);
        when(square.customerById("CUST")).thenReturn(Optional.of(noEmail));
        assertThatThrownBy(() -> service.send(b, lead, "CUST", null, new DepositInvoiceService.Send(10000, "nope", "req-0009-abcd", false), "k"))
                .hasMessageContaining("email");
        service.send(b, lead, "CUST", null, new DepositInvoiceService.Send(10000, "new@example.com", "req-0010-abcd", false), "k");
        verify(square).setCustomerEmail("CUST", "new@example.com");
    }

    @Test
    @DisplayName("when Square refuses, the draft is cancelled, nothing is sent and the failure is on record")
    void squareFailure() throws Exception {
        when(square.publishInvoice(anyString(), anyInt(), anyString())).thenThrow(new IllegalStateException("boom"));
        assertThatThrownBy(() -> service.send(b, lead, "CUST", "t@example.com", send(10000, "req-0011-abcd"), "k"))
                .hasMessageContaining("Nothing was sent");
        verify(square).cancelInvoice("inv1", 0);
        assertThat(jdbc.queryForObject("SELECT status FROM deposit_invoice WHERE request_id = 'req-0011-abcd'", String.class)).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("cancelling an unpaid invoice goes through Square; a paid one cannot be cancelled")
    void cancel() throws Exception {
        DepositInvoiceService.Invoice done = service.send(b, lead, "CUST", "t@example.com", send(10000, "req-0012-abcd"), "k");
        when(square.invoiceById("inv1")).thenReturn(Optional.of(invoice("inv1", 1, "UNPAID", "2026-12-20T19:00:01Z")));
        when(square.cancelInvoice("inv1", 1)).thenReturn(invoice("inv1", 2, "CANCELED", "2026-12-20T19:00:01Z"));
        assertThat(service.cancel(b, lead, done.id(), "k").status()).isEqualTo("CANCELED");
        when(square.invoiceById("inv1")).thenReturn(Optional.of(invoice("inv1", 2, "PAID", "2026-12-20T19:00:01Z")));
        assertThatThrownBy(() -> service.cancel(b, lead, done.id(), "k")).hasMessageContaining("waiting for payment");
    }

    @Test
    @DisplayName("the panel shows invoices made by hand in Square and the reminder dates of the next visit")
    void panel() throws Exception {
        when(square.depositInvoicesForCustomer("CUST")).thenReturn(List.of(invoice("manual1", 1, "UNPAID", "2026-12-18T10:00:00Z")));
        when(square.orderLineNames("ORD")).thenReturn(List.of("Deposit"));
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, appointment_segments_json) "
                + "VALUES (?, 'BK1', 'CUST', 'ACCEPTED', ?, '[]'::jsonb)", b, java.sql.Timestamp.from(Instant.parse("2026-12-28T22:00:00Z"))); // Mon Dec 28, 2 PM
        DepositInvoiceService.Panel panel = service.panel(b, lead, "Tiffany", "t@example.com", "CUST");
        assertThat(panel.blocked()).isNull();
        assertThat(panel.defaultCents()).isEqualTo(10000);
        assertThat(panel.invoices()).extracting(DepositInvoiceService.Invoice::squareInvoiceId).containsExactly("manual1");
        assertThat(panel.invoices().get(0).origin()).isEqualTo("SQUARE");
        assertThat(panel.appointment().threeDayReminder()).isTrue(); // 8 days ahead
        assertThat(panel.appointment().threeDayDate()).isEqualTo("2026-12-25");
        assertThat(panel.appointment().oneDayDate()).isEqualTo("2026-12-27");
    }

    @Test
    @DisplayName("less than five days to the visit: the panel promises only the day-before reminder")
    void panelLateVisit() {
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, appointment_segments_json) "
                + "VALUES (?, 'BK2', 'CUST', 'ACCEPTED', ?, '[]'::jsonb)", b, java.sql.Timestamp.from(Instant.parse("2026-12-23T22:00:00Z")));
        DepositInvoiceService.Panel panel = service.panel(b, lead, "Tiffany", "t@example.com", "CUST");
        assertThat(panel.appointment().threeDayReminder()).isFalse();
        assertThat(panel.appointment().threeDayDate()).isNull();
        assertThat(panel.appointment().oneDayDate()).isEqualTo("2026-12-22");
    }

    @Test
    @DisplayName("an amount with no Deposit item of that price is billed as a Deposit line at that price")
    void customAmountUsesAPlainLine() throws Exception {
        when(square.createDepositOrder(eq("CUST"), eq(null), anyLong(), anyString())).thenReturn("ORD");
        service.send(b, lead, "CUST", "t@example.com", send(7500, "req-0013-abcd"), "k");
        verify(square).createDepositOrder("CUST", null, 7500, "req-0013-abcd-order");
    }
}
