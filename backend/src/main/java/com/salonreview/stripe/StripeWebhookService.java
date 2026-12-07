package com.salonreview.stripe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;

/**
 * Stripe events. The signature is the check: the business and mode are those whose signing secret matches. Handling an
 * event twice changes nothing; an event that failed is not remembered, so Stripe delivers it again.
 */
@Service
public class StripeWebhookService {

    private static final Logger log = LoggerFactory.getLogger(StripeWebhookService.class);

    private final JdbcTemplate jdbc;
    private final StripeConnectionService connections;
    private final StripeInvoiceService invoices;
    private final StripeHistoryService history;
    private final StripeApi api;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public StripeWebhookService(JdbcTemplate jdbc, StripeConnectionService connections, StripeInvoiceService invoices,
                                StripeHistoryService history, StripeApi api) {
        this(jdbc, connections, invoices, history, api, Clock.systemUTC());
    }

    StripeWebhookService(JdbcTemplate jdbc, StripeConnectionService connections, StripeInvoiceService invoices,
                         StripeHistoryService history, StripeApi api, Clock clock) {
        this.jdbc = jdbc;
        this.connections = connections;
        this.invoices = invoices;
        this.history = history;
        this.api = api;
        this.clock = clock;
    }

    /** {@code false} when no saved secret matches the signature. */
    public boolean receive(byte[] body, String signature) {
        StripeConnectionService.WebhookSecret match = connections.webhookSecrets().stream()
                .filter(s -> StripeWebhookSignature.matches(s.secret(), body, signature, clock.instant()))
                .findFirst().orElse(null);
        if (match == null) return false;
        JsonNode event;
        try {
            event = json.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        long businessId = match.businessId();
        // A test secret never vouches for live data, and the other way round.
        if (event.path("livemode").asBoolean() != (match.mode() == StripeConnectionService.Mode.LIVE)) return false;
        String id = event.path("id").asText();
        jdbc.update("UPDATE stripe_connection SET last_webhook_at = now() WHERE business_id = ?", businessId);
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM stripe_webhook_event "
                + "WHERE business_id = ? AND event_id = ?)", Boolean.class, businessId, id))) {
            return true;
        }
        String type = event.path("type").asText();
        JsonNode object = event.path("data").path("object");
        switch (type) {
            case "invoice.paid", "invoice.payment_failed", "invoice.voided", "invoice.finalized", "invoice.sent" ->
                    invoices.webhook(businessId, type, object);
            // Payments of invoices are covered by invoice.paid; this is for payment links and checkouts.
            case "payment_intent.succeeded" -> {
                if (StripeHistoryService.idOf(object.path("invoice")) == null) {
                    paymentIntent(businessId, match.mode(), object);
                }
            }
            case "charge.refunded" -> history.handleCharge(businessId, object, null);
            default -> log.debug("Stripe event {} ignored", type);
        }
        jdbc.update("INSERT INTO stripe_webhook_event (business_id, event_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                businessId, id);
        return true;
    }

    private void paymentIntent(long businessId, StripeConnectionService.Mode mode, JsonNode intent) {
        String chargeId = StripeHistoryService.idOf(intent.path("latest_charge"));
        // The charge can only be read with the key of the same mode; the history import catches up otherwise.
        if (chargeId == null || connections.get(businessId).activeMode() != mode) return;
        String key = connections.activeKey(businessId).orElse(null);
        if (key == null) return;
        JsonNode charge = read(api.get(key, "/v1/charges/" + chargeId + "?expand%5B%5D=customer"));
        if (charge == null) throw new IllegalStateException("Stripe charge not readable, to be delivered again");
        JsonNode sessions = read(api.get(key, "/v1/checkout/sessions?payment_intent=" + intent.path("id").asText()
                + "&expand%5B%5D=data.line_items"));
        history.handleCharge(businessId, charge, sessions == null ? null : sessions.path("data").get(0));
    }

    private JsonNode read(StripeApi.Response response) {
        if (response.status() != 200) return null;
        try {
            return json.readTree(response.body());
        } catch (IOException e) {
            return null;
        }
    }
}
