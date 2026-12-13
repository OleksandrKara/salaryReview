package com.salonreview.deposit;

import static org.assertj.core.api.Assertions.assertThat;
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
import com.salonreview.telegram.TelegramNotificationService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** The managers' reminders for unpaid deposit invoices, from Square's real status and the next visit. */
@SpringBootTest
@Transactional
class DepositReminderServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private SquareClient square;
    private SquareClientProvider squares;
    private TelegramNotificationService telegram;
    private long b;
    private String status = "UNPAID";

    private DepositInvoice invoice(String id, String createdAt) throws Exception {
        return DepositInvoice.from(JSON.readTree("{\"id\":\"" + id + "\",\"version\":1,\"order_id\":\"ORD-" + id + "\",\"invoice_number\":\"002070\","
                + "\"status\":\"" + status + "\",\"created_at\":\"" + createdAt + "\",\"public_url\":\"https://pay.test/" + id + "\","
                + "\"payment_requests\":[{\"due_date\":\"2026-12-20\",\"computed_amount_money\":{\"amount\":10000,\"currency\":\"USD\"}}],"
                + "\"primary_recipient\":{\"customer_id\":\"CUST\",\"given_name\":\"Tiffany\",\"family_name\":\"Stanley\"}}"));
    }

    private DepositReminderService at(String instant) {
        Clock clock = Clock.fixed(Instant.parse(instant), ZoneId.of("UTC"));
        DepositInvoiceService deposits = new DepositInvoiceService(jdbc, squares, clock, Set.of(b));
        return new DepositReminderService(jdbc, deposits, squares, telegram, clock, "https://crm.test");
    }

    private void visit(String startUtc) {
        jdbc.update("DELETE FROM square_booking WHERE business_id = ?", b);
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, appointment_segments_json) "
                + "VALUES (?, ?, 'CUST', 'ACCEPTED', ?, '[]'::jsonb)", b, "BK-" + UUID.randomUUID(), java.sql.Timestamp.from(Instant.parse(startUtc)));
    }

    @BeforeEach
    void fixture() throws Exception {
        b = businesses.saveAndFlush(Business.builder().name("Deposit reminder test").shortCode("depr-" + UUID.randomUUID())
                .timezone("America/Los_Angeles").active(true).build()).getId();
        square = mock(SquareClient.class);
        squares = mock(SquareClientProvider.class);
        when(squares.forBusiness(b)).thenReturn(square);
        when(square.recentDepositInvoices()).thenAnswer(inv -> List.of(invoice("inv1", "2026-12-20T19:00:00Z")));
        when(square.orderLineNames("ORD-inv1")).thenReturn(List.of("Deposit"));
        telegram = mock(TelegramNotificationService.class);
        when(telegram.sendHtmlAlert(eq(b), anyString(), anyString(), anyString())).thenReturn(true);
        visit("2026-12-28T22:00:00Z"); // Mon Dec 28, 2 PM Pacific, 8 days after the invoice
    }

    @Test
    @DisplayName("three days before, then one day before, each once, and only while the invoice is unpaid")
    void schedule() {
        assertThat(at("2026-12-25T16:59:00Z").remind(b)).isZero(); // 8:59 Pacific
        assertThat(at("2026-12-25T17:05:00Z").remind(b)).isEqualTo(1);
        assertThat(at("2026-12-25T18:00:00Z").remind(b)).isZero();
        assertThat(at("2026-12-27T17:05:00Z").remind(b)).isEqualTo(1);
        assertThat(at("2026-12-27T20:00:00Z").remind(b)).isZero();
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(telegram, org.mockito.Mockito.times(2)).sendHtmlAlert(eq(b), text.capture(), anyString(), anyString());
        assertThat(text.getAllValues().get(0)).contains("Deposit not paid").contains("Tiffany Stanley").contains("$100").contains("in 3 days").contains("Mon, Dec 28 at 2:00 PM");
        assertThat(text.getAllValues().get(1)).contains("tomorrow");
    }

    @Test
    @DisplayName("an invoice paid by then is never reminded")
    void paidIsSilent() {
        status = "PAID";
        assertThat(at("2026-12-25T17:05:00Z").remind(b)).isZero();
        assertThat(at("2026-12-27T17:05:00Z").remind(b)).isZero();
        verify(telegram, never()).sendHtmlAlert(eq(b), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("an invoice made four days before the visit gets only the day-before reminder")
    void lateInvoice() throws Exception {
        when(square.recentDepositInvoices()).thenAnswer(inv -> List.of(invoice("inv1", "2026-12-24T19:00:00Z")));
        assertThat(at("2026-12-25T17:05:00Z").remind(b)).isZero();
        assertThat(at("2026-12-27T17:05:00Z").remind(b)).isEqualTo(1);
    }

    @Test
    @DisplayName("an invoice that is not a deposit is not watched")
    void otherInvoicesAreIgnored() {
        when(square.orderLineNames("ORD-inv1")).thenReturn(List.of("Touch-up"));
        assertThat(at("2026-12-25T17:05:00Z").remind(b)).isZero();
    }

    @Test
    @DisplayName("no upcoming visit: nothing to count back from")
    void noVisit() {
        jdbc.update("DELETE FROM square_booking WHERE business_id = ?", b);
        assertThat(at("2026-12-25T17:05:00Z").remind(b)).isZero();
    }

    @Test
    @DisplayName("nothing at night; the reminder waits for the next run in working hours")
    void nightWaits() {
        assertThat(at("2026-12-26T05:30:00Z").remind(b)).isZero(); // 21:30 Pacific on the 25th
        assertThat(at("2026-12-25T17:05:00Z").remind(b)).isEqualTo(1);
    }

    @Test
    @DisplayName("when the visit moves, the reminders are counted again from the new date")
    void visitMoved() {
        assertThat(at("2026-12-25T17:05:00Z").remind(b)).isEqualTo(1);
        visit("2027-01-07T22:00:00Z"); // moved to Jan 7
        assertThat(at("2027-01-04T17:05:00Z").remind(b)).isEqualTo(1); // three days before the new date
    }

    @Test
    @DisplayName("a failed Telegram send is retried on the next run, not marked as sent")
    void telegramFailureRetries() {
        when(telegram.sendHtmlAlert(eq(b), anyString(), anyString(), anyString())).thenReturn(false, true);
        assertThat(at("2026-12-25T17:05:00Z").remind(b)).isZero();
        assertThat(at("2026-12-25T17:20:00Z").remind(b)).isEqualTo(1);
    }

    @Test
    @DisplayName("the button opens the lead card when the client has one")
    void linkToLead() {
        long lead = jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, outcome, square_customer_id) VALUES (?, 'Procedure', 'Other', 'MATCHED', 'CUST') RETURNING id", Long.class, b);
        at("2026-12-25T17:05:00Z").remind(b);
        verify(telegram).sendHtmlAlert(eq(b), anyString(), eq("Open"), eq("https://crm.test/admin/leads/" + lead + "?business=" + b));
    }
}
