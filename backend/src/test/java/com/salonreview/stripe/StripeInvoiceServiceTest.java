package com.salonreview.stripe;

import com.salonreview.config.SeoCredentialCipher;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Invoices from the lead card against a fake Stripe. Today is Mar 1, 2027. */
@SpringBootTest
@Transactional
class StripeInvoiceServiceTest {

    private static final String TEST_KEY = "rk_" + "test_" + "FakeKeyForTestsOnly1234";
    private static final String LIVE_KEY = "rk_" + "live_" + "FakeKeyForTestsOnly5678";
    private static final LocalDate TODAY = LocalDate.of(2027, 3, 1);

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private final FakeStripe stripe = new FakeStripe();
    private StripeConnectionService connections;
    private StripeInvoiceService service;
    private long b;
    private long lead;

    @BeforeEach
    void setUp() {
        SeoCredentialCipher cipher = new SeoCredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));
        StripeApi api = new StripeApi(stripe.url());
        connections = new StripeConnectionService(jdbc, cipher, api);
        service = new StripeInvoiceService(jdbc, connections, api,
                Clock.fixed(Instant.parse("2027-03-01T20:00:00Z"), ZoneOffset.UTC));
        b = businesses.save(Business.builder().name("Stripe").shortCode("si-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
        lead = jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, email, outcome) "
                + "VALUES (?, 'Academy', 'test', 'test.stripe.student@example.com', 'CREATED') RETURNING id", Long.class, b);
        connections.save(b, new StripeConnectionService.Update(null, TEST_KEY, null));
    }

    @AfterEach
    void tearDown() {
        stripe.close();
    }

    private static StripeInvoiceService.Form form(StripeInvoiceService.Kind kind, LocalDate start, String discount,
                                                  StripeInvoiceService.DiscountType type, String requestId,
                                                  Long total, boolean again) {
        return new StripeInvoiceService.Form(kind, null, "Test Student", "test.stripe.student@example.com", "basic-brows",
                "Basic Brows", start, BigDecimal.valueOf(2500), BigDecimal.valueOf(1000), null, type,
                discount == null ? null : new BigDecimal(discount), discount == null ? null : "Two courses", null, null,
                requestId, total, again);
    }

    private static StripeInvoiceService.Form deposit(String requestId, boolean again) {
        return form(StripeInvoiceService.Kind.DEPOSIT, TODAY.plusDays(60), null, null, requestId, 100000L, again);
    }

    private List<String> timeline() {
        return jdbc.queryForList("SELECT text FROM lead_events WHERE lead_id = ? ORDER BY id", String.class, lead);
    }

    @Autowired private tools.jackson.databind.ObjectMapper web;

    @Test
    @DisplayName("the preview request of the lead card has no confirmation fields yet")
    void previewJsonWithoutConfirmation() {
        var parsed = web.readValue("{\"kind\":\"DEPOSIT\"}", StripeInvoiceService.Form.class);
        assertThat(parsed.confirmDuplicate()).isNull();
    }

    @Test
    @DisplayName("balance: tuition less deposit less discount, due 14 days before the course, today when it is closer")
    void previewMath() {
        var p = service.preview(b, lead, form(StripeInvoiceService.Kind.BALANCE, TODAY.plusDays(60), "300",
                StripeInvoiceService.DiscountType.AMOUNT, null, null, false));
        assertThat(p.lines()).extracting(StripeInvoiceService.Line::amountCents).containsExactly(250000L, -100000L, -30000L);
        assertThat(p.totalCents()).isEqualTo(120000);
        assertThat(p.dueDate()).isEqualTo(TODAY.plusDays(46));

        var soon = service.preview(b, lead, form(StripeInvoiceService.Kind.BALANCE, TODAY.plusDays(10), "10",
                StripeInvoiceService.DiscountType.PERCENT, null, null, false));
        assertThat(soon.dueDate()).isEqualTo(TODAY);
        assertThat(soon.discountCents()).isEqualTo(25000);

        assertThatThrownBy(() -> service.preview(b, lead, form(StripeInvoiceService.Kind.DEPOSIT, null, "1000",
                StripeInvoiceService.DiscountType.AMOUNT, null, null, false))).hasMessageContaining("more than zero");
        assertThat(stripe.writes).isEmpty();
    }

    @Test
    @DisplayName("creates, finalizes and has Stripe email the invoice; the same request twice makes one")
    void createOnce() {
        var invoice = service.create(b, lead, deposit("request-0001", false), "alex");
        var again = service.create(b, lead, deposit("request-0001", false), "alex");

        assertThat(again.id()).isEqualTo(invoice.id());
        assertThat(stripe.invoices).hasSize(1);
        var sent = stripe.invoices.get("in_1");
        assertThat(sent.sends).isEqualTo(1);
        assertThat(sent.total).isEqualTo(100000);
        assertThat(sent.form).containsEntry("collection_method", "send_invoice")
                .containsEntry("metadata[lead_id]", String.valueOf(lead))
                .containsEntry("payment_settings[payment_method_types][0]", "card")
                .containsEntry("payment_settings[payment_method_types][4]", "klarna");
        assertThat(stripe.products).containsExactly("academy_basic-brows");
        assertThat(invoice.status()).isEqualTo("OPEN");
        assertThat(invoice.sentAt()).isNotNull();
        assertThat(invoice.hostedUrl()).contains("in_1");
        assertThat(timeline()).hasSize(2);
        assertThat(timeline().get(1)).startsWith("Stripe (test): счёт отправлен на test.stripe.student@example.com");
    }

    @Test
    @DisplayName("a second invoice of the same type needs an explicit yes")
    void duplicateNeedsConfirmation() {
        service.create(b, lead, deposit("request-0001", false), "alex");

        assertThatThrownBy(() -> service.create(b, lead, deposit("request-0002", false), "alex"))
                .isInstanceOf(StripeInvoiceException.class).extracting("code").isEqualTo("DUPLICATE");
        service.create(b, lead, deposit("request-0003", true), "alex");

        assertThat(stripe.invoices).hasSize(2);
    }

    @Test
    @DisplayName("live mode: preview works, nothing at all is written to Stripe")
    void liveRefusesWrites() {
        connections.save(b, new StripeConnectionService.Update(StripeConnectionService.Mode.LIVE, null, LIVE_KEY));

        assertThat(service.preview(b, lead, deposit(null, false)).blocked()).isEqualTo("LIVE");
        assertThatThrownBy(() -> service.create(b, lead, deposit("request-0001", false), "alex"))
                .isInstanceOf(StripeApi.LiveWriteRefusedException.class);
        assertThatThrownBy(() -> new StripeApi(stripe.url()).post(LIVE_KEY, "/v1/invoices", java.util.Map.of(), null))
                .isInstanceOf(StripeApi.LiveWriteRefusedException.class);
        assertThatThrownBy(() -> new StripeApi(stripe.url()).delete(LIVE_KEY, "/v1/customers/cus_1"))
                .isInstanceOf(StripeApi.LiveWriteRefusedException.class);
        assertThat(stripe.writes).isEmpty();
    }

    @Test
    @DisplayName("a refused invoice leaves no draft and no row, and shows Stripe's reason")
    void failureCleansUp() {
        stripe.failPath = "/v1/invoices/in_1/finalize";
        stripe.failMessage = "klarna is not activated";

        assertThatThrownBy(() -> service.create(b, lead, deposit("request-0001", false), "alex"))
                .hasMessageContaining("klarna is not activated");

        assertThat(stripe.invoices).isEmpty();
        assertThat(service.list(b, lead)).isEmpty();
    }

    @Test
    @DisplayName("a failed email keeps the open invoice, which can be sent again")
    void sendCanBeRetried() {
        stripe.failPath = "/v1/invoices/in_1/send";
        var invoice = service.create(b, lead, deposit("request-0001", false), "alex");
        assertThat(invoice.sentAt()).isNull();
        assertThat(invoice.lastError()).startsWith("Created but not sent");

        stripe.failPath = null;
        assertThat(service.send(b, lead, invoice.id(), "alex").sentAt()).isNotNull();
    }

    @Test
    @DisplayName("void withdraws an open invoice; paid and overdue are written to the timeline once")
    void voidAndStatuses() {
        var first = service.create(b, lead, deposit("request-0001", false), "alex");
        assertThat(service.voidInvoice(b, lead, first.id(), "alex").status()).isEqualTo("VOID");

        var second = service.create(b, lead, deposit("request-0002", false), "alex");
        jdbc.update("UPDATE stripe_invoice SET due_date = ? WHERE id = ?", java.sql.Date.valueOf(TODAY.minusDays(1)), second.id());
        service.refresh(b, lead, second.id());
        service.refresh(b, lead, second.id());
        assertThat(timeline()).filteredOn(t -> t.contains("просрочен")).hasSize(1);

        stripe.invoices.get("in_2").status = "paid";
        assertThatThrownBy(() -> service.voidInvoice(b, lead, second.id(), "alex")).hasMessageContaining("just paid");
        service.refresh(b, lead, second.id());
        assertThat(service.list(b, lead).get(0).status()).isEqualTo("PAID");
        assertThat(timeline()).filteredOn(t -> t.contains("оплачен")).hasSize(1);
    }
}
