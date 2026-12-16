package com.salonreview.stripe;

import com.salonreview.config.SeoCredentialCipher;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.telegram.TelegramNotificationService;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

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
    private static final Instant NOW = Instant.parse("2027-03-01T20:00:00Z");
    private static final String SECRET = "whsec_" + "FakeForTestsOnly";
    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);
    private StripeHistoryService history;
    private StripeWebhookService webhooks;

    @BeforeEach
    void setUp() {
        SeoCredentialCipher cipher = new SeoCredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));
        StripeApi api = new StripeApi(stripe.url());
        connections = new StripeConnectionService(jdbc, cipher, api);
        service = new StripeInvoiceService(jdbc, connections, api,
                Clock.fixed(NOW, ZoneOffset.UTC), telegram, "https://app.example");
        history = new StripeHistoryService(jdbc, connections, api);
        webhooks = new StripeWebhookService(jdbc, connections, service, history, api, Clock.fixed(NOW, ZoneOffset.UTC));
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
        assertThat(timeline().get(1)).startsWith("Stripe (test): invoice sent to test.stripe.student@example.com");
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
    @DisplayName("live mode with the owner's Live invoices switch on: the invoice is made as live; switched off again, it is refused")
    void liveInvoicesWhenSwitchedOn() {
        connections.save(b, new StripeConnectionService.Update(StripeConnectionService.Mode.LIVE, null, LIVE_KEY));
        connections.setLiveInvoices(b, true);

        assertThat(service.preview(b, lead, deposit(null, false)).blocked()).isNull();
        var made = service.create(b, lead, deposit("request-live-1", false), "alex");
        assertThat(made.livemode()).isTrue();
        assertThat(stripe.writes).isNotEmpty();
        assertThat(timeline().get(0)).startsWith("Stripe: invoice created");

        connections.setLiveInvoices(b, false);
        assertThat(service.preview(b, lead, deposit(null, false)).blocked()).isEqualTo("LIVE");
        assertThatThrownBy(() -> service.create(b, lead, deposit("request-live-2", true), "alex"))
                .isInstanceOf(StripeApi.LiveWriteRefusedException.class);
    }

    @Test
    @DisplayName("a live invoice can be voided while Live invoices is on; it then drops out of the unpaid reminders")
    void liveInvoiceCanBeVoided() {
        connections.save(b, new StripeConnectionService.Update(StripeConnectionService.Mode.LIVE, null, LIVE_KEY));
        connections.setLiveInvoices(b, true);
        var made = service.create(b, lead, deposit("request-live-void", false), "alex");
        assertThat(made.livemode()).isTrue();
        assertThat(made.status()).isEqualTo("OPEN");

        assertThat(service.voidInvoice(b, lead, made.id(), "alex").status()).isEqualTo("VOID");
        assertThat(stripe.invoices.get("in_1").status).isEqualTo("void");
        assertThat(timeline().get(timeline().size() - 1)).startsWith("Stripe: invoice voided");
        // the reminder only looks at open invoices
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stripe_invoice WHERE business_id = ? AND status = 'OPEN'", Integer.class, b)).isZero();
        // voiding again is harmless
        assertThat(service.voidInvoice(b, lead, made.id(), "alex").status()).isEqualTo("VOID");
    }

    @Test
    @DisplayName("the switch needs a saved live key")
    void switchNeedsLiveKey() {
        assertThatThrownBy(() -> connections.setLiveInvoices(b, true)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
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
        assertThat(timeline()).filteredOn(t -> t.contains("overdue")).hasSize(1);

        stripe.invoices.get("in_2").status = "paid";
        assertThatThrownBy(() -> service.voidInvoice(b, lead, second.id(), "alex")).hasMessageContaining("just paid");
        service.refresh(b, lead, second.id());
        assertThat(service.list(b, lead).get(0).status()).isEqualTo("PAID");
        assertThat(timeline()).filteredOn(t -> t.contains("paid")).hasSize(1);
    }

    private boolean deliver(String eventId, String type, String object, String secret, Instant signedAt) {
        byte[] body = ("{\"id\":\"" + eventId + "\",\"livemode\":false,\"type\":\"" + type + "\",\"data\":{\"object\":"
                + object + "}}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String t = String.valueOf(signedAt.getEpochSecond());
        return webhooks.receive(body, "t=" + t + ",v1=" + java.util.HexFormat.of().formatHex(StripeWebhookSignature.sign(secret, t, body)));
    }

    @Test
    @DisplayName("webhook: wrong secret or old signature is refused; invoice.paid marks paid and alerts once")
    void webhookPaid() {
        connections.saveWebhook(b, SECRET, null);
        service.create(b, lead, deposit("request-0001", false), "alex");
        String paid = "{\"id\":\"in_1\",\"status\":\"paid\",\"status_transitions\":{\"paid_at\":1800000000}}";

        assertThat(deliver("evt_1", "invoice.paid", paid, "whsec_" + "other", NOW)).isFalse();
        assertThat(deliver("evt_1", "invoice.paid", paid, SECRET, NOW.minusSeconds(301))).isFalse();
        assertThat(service.list(b, lead).get(0).status()).isEqualTo("OPEN");

        assertThat(deliver("evt_1", "invoice.paid", paid, SECRET, NOW)).isTrue();
        assertThat(deliver("evt_1", "invoice.paid", paid, SECRET, NOW)).isTrue();
        assertThat(deliver("evt_2", "invoice.paid", paid, SECRET, NOW)).isTrue();

        assertThat(service.list(b, lead).get(0).status()).isEqualTo("PAID");
        assertThat(timeline()).filteredOn(t -> t.contains("paid")).hasSize(1);
        verify(telegram, times(1)).sendHtmlAlert(eq(b), contains("Paid</b>: Test Student, $1,000, Basic Brows"),
                any(), eq("https://app.example/admin/leads/" + lead + "?business=" + b));
    }

    @Test
    @DisplayName("webhook: a refund of an invoice payment is written on the invoiced lead once")
    void webhookRefund() {
        connections.saveWebhook(b, SECRET, null);
        service.create(b, lead, deposit("request-0001", false), "alex");
        String charge = "{\"id\":\"ch_1\",\"status\":\"succeeded\",\"invoice\":\"in_1\",\"amount\":100000,"
                + "\"amount_refunded\":40000,\"currency\":\"usd\",\"created\":1800000000,\"livemode\":false}";

        deliver("evt_1", "charge.refunded", charge, SECRET, NOW);
        deliver("evt_2", "charge.refunded", charge, SECRET, NOW);

        assertThat(timeline()).filteredOn(t -> t.contains("refund $400")).hasSize(1);
    }

    @Test
    @DisplayName("the 15 minute check finds a payment the webhook missed")
    void pollFindsPayment() {
        service.create(b, lead, deposit("request-0001", false), "alex");
        stripe.invoices.get("in_1").status = "paid";

        service.pollOpen();

        assertThat(service.list(b, lead).get(0).status()).isEqualTo("PAID");
    }

    @Test
    @DisplayName("an unpaid invoice is reminded after 48 hours, once; paid and voided ones never")
    void unpaidReminder() {
        org.mockito.Mockito.when(telegram.sendHtmlAlert(any(), any(), any(), any())).thenReturn(true);
        var open = service.create(b, lead, deposit("request-0001", false), "alex");
        var voided = service.create(b, lead, deposit("request-0002", true), "alex");
        var paid = service.create(b, lead, deposit("request-0003", true), "alex");
        service.voidInvoice(b, lead, voided.id(), "alex");
        stripe.invoices.get("in_3").status = "paid"; // paid, the app has not heard yet
        var later = new StripeReminderService(jdbc, service, telegram, Clock.fixed(NOW.plusSeconds(47 * 3600), ZoneOffset.UTC), "https://app.example");
        assertThat(later.remind(b)).isZero();

        var due = new StripeReminderService(jdbc, service, telegram, Clock.fixed(NOW.plusSeconds(49 * 3600), ZoneOffset.UTC), "https://app.example");
        assertThat(due.remind(b)).isEqualTo(1);
        assertThat(due.remind(b)).isZero();

        assertThat(jdbc.queryForObject("SELECT reminder_count FROM stripe_invoice WHERE id = ?", Integer.class, open.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM stripe_invoice WHERE id = ?", String.class, paid.id())).isEqualTo("PAID");
        verify(telegram, times(1)).sendHtmlAlert(eq(b), contains("Invoice not paid"), any(), any());

        due.save(b, new StripeReminderService.Settings(true, 48, 24));
        var repeat = new StripeReminderService(jdbc, service, telegram, Clock.fixed(NOW.plusSeconds(74 * 3600), ZoneOffset.UTC), "https://app.example");
        assertThat(repeat.remind(b)).isEqualTo(1);
        repeat.save(b, new StripeReminderService.Settings(false, 48, 24));
        assertThat(repeat.remind(b)).isZero();
    }

    @Test
    @DisplayName("when the draft cannot be deleted the row is kept and later picked up as an open invoice")
    void undeletableDraftIsKept() {
        stripe.failPath = "/v1/invoices/in_1";
        assertThatThrownBy(() -> service.create(b, lead, deposit("request-0001", false), "alex"))
                .isInstanceOf(StripeInvoiceException.class);
        assertThat(service.list(b, lead)).singleElement().satisfies(i -> assertThat(i.status()).isEqualTo("CREATING"));

        stripe.failPath = null;
        stripe.invoices.get("in_1").status = "open";
        jdbc.update("UPDATE stripe_invoice SET created_at = ? WHERE lead_id = ?",
                java.sql.Timestamp.from(NOW.minusSeconds(3600)), lead);
        service.pollOpen();

        assertThat(service.list(b, lead)).singleElement().satisfies(i -> assertThat(i.status()).isEqualTo("OPEN"));
    }
}
