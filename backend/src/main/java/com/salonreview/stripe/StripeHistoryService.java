package com.salonreview.stripe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.marketing.LeadFollowUpService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Reads every past payment from Stripe (GET only, safe with a live key) and writes one timeline entry on the lead it
 * belongs to. A payment is tied to a lead only when its email and phone point to exactly one person; the rest wait in
 * {@code stripe_unmatched_payment}. Failed and fully refunded charges are not payments. Running it again adds nothing
 * twice and records refunds made since.
 */
@Service
public class StripeHistoryService {

    public record Report(StripeConnectionService.Mode mode, int payments, long paymentsCents, int matched, long matchedCents,
                         int newEntries, int unmatched, long unmatchedCents, int ambiguous, int failed, int refunded,
                         int otherCurrency, List<String> warnings) {
    }

    public record Unmatched(String stripeId, boolean livemode, String reason, String email, String phone, String payerName,
                            long amountCents, String currency, String description, Instant paidAt,
                            String candidateLeadIds) {
    }

    private record Payment(String id, boolean livemode, long amount, long refunded, String currency, String description,
                           Instant paidAt, Set<String> emails, Set<String> phones, String name) {
    }

    private static final int MAX_PAGES = 1000;

    private final JdbcTemplate jdbc;
    private final StripeConnectionService connections;
    private final StripeApi api;
    private final ObjectMapper json = new ObjectMapper();
    private final Set<Long> running = ConcurrentHashMap.newKeySet();

    public StripeHistoryService(JdbcTemplate jdbc, StripeConnectionService connections, StripeApi api) {
        this.jdbc = jdbc;
        this.connections = connections;
        this.api = api;
    }

    public Report importHistory(long businessId) {
        if (!running.add(businessId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The import is already running");
        }
        try {
            return run(businessId);
        } finally {
            running.remove(businessId);
        }
    }

    public List<Unmatched> unmatched(long businessId) {
        return jdbc.query("SELECT stripe_id, livemode, reason, email, phone, payer_name, amount_cents - refunded_cents, "
                        + "currency, description, paid_at, candidate_lead_ids FROM stripe_unmatched_payment "
                        + "WHERE business_id = ? ORDER BY paid_at DESC LIMIT 500",
                (rs, i) -> new Unmatched(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9), rs.getTimestamp(10).toInstant(),
                        rs.getString(11)), businessId);
    }

    private Report run(long businessId) {
        String key = connections.activeKey(businessId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.CONFLICT, "Save a Stripe key first"));
        StripeConnectionService.Mode mode = connections.get(businessId).activeMode();
        List<String> warnings = new ArrayList<>();

        // Invoices and checkout sessions only add what was bought and who paid; the money is counted from charges.
        Map<String, JsonNode> invoices = new HashMap<>();
        optional("invoices", warnings, () -> each(key, "/v1/invoices?status=paid", n -> invoices.put(n.path("id").asText(), n)));
        Map<String, JsonNode> sessions = new HashMap<>();
        optional("checkout sessions", warnings, () -> each(key, "/v1/checkout/sessions?expand%5B%5D=data.line_items", n -> {
            String intent = idOf(n.path("payment_intent"));
            if (intent != null) sessions.put(intent, n);
        }));

        List<JsonNode> charges = new ArrayList<>();
        each(key, "/v1/charges?expand%5B%5D=data.customer", charges::add);

        People people = people(businessId);
        int payments = 0, matched = 0, newEntries = 0, unmatched = 0, ambiguous = 0, failed = 0, refunded = 0, other = 0;
        long paymentsCents = 0, matchedCents = 0, unmatchedCents = 0;
        for (JsonNode charge : charges) {
            if (!"succeeded".equals(charge.path("status").asText()) || !charge.path("captured").asBoolean(true)) {
                failed++;
                continue;
            }
            Payment p = payment(charge, invoices, sessions);
            long net = p.amount() - p.refunded();
            if (net <= 0) {
                refunded++;
                // A fully refunded invoice payment is kept at zero, or the paid invoice would still count as money.
                Long owner = invoiceLead(businessId, idOf(charge.path("invoice")));
                if (owner != null) markSeen(businessId, owner, p);
                recordRefund(businessId, p);
                jdbc.update("DELETE FROM stripe_unmatched_payment WHERE business_id = ? AND stripe_id = ?", businessId, p.id());
                continue;
            }
            // Sums are only added up in dollars; another currency is counted but not summed.
            long summed = "usd".equals(p.currency()) ? net : 0;
            if (summed == 0) other++;
            payments++;
            paymentsCents += summed;
            Long known = jdbc.query("SELECT lead_id FROM stripe_payment_seen WHERE business_id = ? AND stripe_id = ?",
                    rs -> rs.next() ? rs.getLong(1) : null, businessId, p.id());
            if (known != null) {
                recordRefund(businessId, p);
                linkInvoice(businessId, p.id(), idOf(charge.path("invoice")));
                matched++;
                matchedCents += summed;
                continue;
            }
            // A payment of an invoice made from a lead card already has its entry on that card.
            Long invoiced = invoiceLead(businessId, idOf(charge.path("invoice")));
            if (invoiced != null) {
                markSeen(businessId, invoiced, p);
                linkInvoice(businessId, p.id(), idOf(charge.path("invoice")));
                recordRefund(businessId, p);
                matched++;
                matchedCents += summed;
                continue;
            }
            Set<Long> candidates = people.match(p.emails(), p.phones());
            if (candidates.size() == 1) {
                newEntries += addEntry(businessId, candidates.iterator().next(), p);
                jdbc.update("DELETE FROM stripe_unmatched_payment WHERE business_id = ? AND stripe_id = ?", businessId, p.id());
                matched++;
                matchedCents += summed;
            } else {
                String reason = candidates.size() > 1 ? "AMBIGUOUS"
                        : p.emails().isEmpty() && p.phones().isEmpty() ? "NO_CONTACT" : "NO_MATCH";
                keepUnmatched(businessId, p, reason, candidates);
                if (candidates.size() > 1) ambiguous++;
                unmatched++;
                unmatchedCents += summed;
            }
        }
        return new Report(mode, payments, paymentsCents, matched, matchedCents, newEntries, unmatched, unmatchedCents,
                ambiguous, failed, refunded, other, warnings);
    }

    /**
     * One charge reported by a webhook: a payment outside our invoices (a payment link) gets its timeline entry the
     * same way the import makes it, and a refund is recorded on whichever lead has the payment.
     */
    void handleCharge(long businessId, JsonNode charge, JsonNode session) {
        if (!"succeeded".equals(charge.path("status").asText())) return;
        Map<String, JsonNode> sessions = new HashMap<>();
        String intent = idOf(charge.path("payment_intent"));
        if (intent != null && session != null) sessions.put(intent, session);
        Payment p = payment(charge, Map.of(), sessions);
        Long invoiced = invoiceLead(businessId, idOf(charge.path("invoice")));
        if (invoiced != null) {
            markSeen(businessId, invoiced, p);
            linkInvoice(businessId, p.id(), idOf(charge.path("invoice")));
        }
        boolean seen = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM stripe_payment_seen WHERE business_id = ? AND stripe_id = ?)",
                Boolean.class, businessId, p.id()));
        if (seen) {
            recordRefund(businessId, p);
            return;
        }
        if (p.amount() <= p.refunded()) {
            jdbc.update("DELETE FROM stripe_unmatched_payment WHERE business_id = ? AND stripe_id = ?", businessId, p.id());
            return;
        }
        Set<Long> candidates = people(businessId).match(p.emails(), p.phones());
        if (candidates.size() == 1) {
            addEntry(businessId, candidates.iterator().next(), p);
            jdbc.update("DELETE FROM stripe_unmatched_payment WHERE business_id = ? AND stripe_id = ?", businessId, p.id());
        } else {
            keepUnmatched(businessId, p, candidates.size() > 1 ? "AMBIGUOUS"
                    : p.emails().isEmpty() && p.phones().isEmpty() ? "NO_CONTACT" : "NO_MATCH", candidates);
        }
    }

    private Payment payment(JsonNode charge, Map<String, JsonNode> invoices, Map<String, JsonNode> sessions) {
        String intent = idOf(charge.path("payment_intent"));
        String invoiceId = idOf(charge.path("invoice"));
        JsonNode invoice = invoiceId == null ? null : invoices.get(invoiceId);
        JsonNode session = intent == null ? null : sessions.get(intent);
        JsonNode customer = charge.path("customer");

        Set<String> emails = new LinkedHashSet<>();
        Set<String> phones = new LinkedHashSet<>();
        List<JsonNode> sources = new ArrayList<>(List.of(charge.path("billing_details"), customer));
        if (session != null) sources.add(session.path("customer_details"));
        for (JsonNode n : sources) {
            addEmail(emails, n.path("email"));
            addPhone(phones, n.path("phone"));
        }
        addEmail(emails, charge.path("receipt_email"));
        if (invoice != null) {
            addEmail(emails, invoice.path("customer_email"));
            addPhone(phones, invoice.path("customer_phone"));
        }

        String name = first(charge.path("billing_details").path("name"), customer.path("name"),
                session == null ? null : session.path("customer_details").path("name"));
        String description = first(
                session == null ? null : session.path("line_items").path("data").path(0).path("description"),
                invoice == null ? null : invoice.path("lines").path("data").path(0).path("description"),
                charge.path("description"));
        return new Payment(charge.path("id").asText(), charge.path("livemode").asBoolean(), charge.path("amount").asLong(),
                charge.path("amount_refunded").asLong(), charge.path("currency").asText("usd"),
                description == null ? "payment" : description.length() > 200 ? description.substring(0, 200) : description,
                Instant.ofEpochSecond(charge.path("created").asLong()), emails, phones, name);
    }

    private Long invoiceLead(long businessId, String stripeInvoiceId) {
        if (stripeInvoiceId == null) return null;
        return jdbc.query("SELECT lead_id FROM stripe_invoice WHERE business_id = ? AND stripe_invoice_id = ?",
                rs -> rs.next() ? rs.getLong(1) : null, businessId, stripeInvoiceId);
    }

    private void linkInvoice(long businessId, String chargeId, String stripeInvoiceId) {
        if (stripeInvoiceId == null) return;
        jdbc.update("UPDATE stripe_payment_seen SET stripe_invoice_id = ? WHERE business_id = ? AND stripe_id = ?",
                stripeInvoiceId, businessId, chargeId);
    }

    private void markSeen(long businessId, long leadId, Payment p) {
        jdbc.update("INSERT INTO stripe_payment_seen (business_id, stripe_id, lead_id, livemode, amount_cents, "
                        + "refunded_cents, currency, description, paid_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                businessId, p.id(), leadId, p.livemode(), p.amount(), 0L, p.currency(), p.description(),
                Timestamp.from(p.paidAt()));
    }

    /** The entry is dated with the payment, so an import does not push old leads to the top of the list. */
    private int addEntry(long businessId, long leadId, Payment p) {
        String text = prefix(p.livemode()) + "payment " + StripeMoney.format(p.amount(), p.currency()) + ", " + p.description()
                + ", " + StripeMoney.day(p.paidAt())
                + (p.refunded() > 0 ? " (refunded " + StripeMoney.format(p.refunded(), p.currency()) + ")" : "");
        // One statement: the entry exists exactly when the payment was newly marked as seen.
        return jdbc.update("""
                WITH seen AS (
                    INSERT INTO stripe_payment_seen (business_id, stripe_id, lead_id, livemode, amount_cents,
                        refunded_cents, currency, description, paid_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING lead_id, business_id
                )
                INSERT INTO lead_events (lead_id, business_id, type, text, created_by, created_at)
                SELECT lead_id, business_id, 'PAYMENT', ?, 'Stripe', ? FROM seen
                """, businessId, p.id(), leadId, p.livemode(), p.amount(), p.refunded(), p.currency(), p.description(),
                Timestamp.from(p.paidAt()), text, Timestamp.from(p.paidAt()));
    }

    /** A refund made after the payment was imported gets its own entry, once per refunded total. */
    private void recordRefund(long businessId, Payment p) {
        jdbc.update("""
                WITH changed AS (
                    UPDATE stripe_payment_seen SET refunded_cents = ?
                    WHERE business_id = ? AND stripe_id = ? AND refunded_cents < ? RETURNING lead_id, business_id
                )
                INSERT INTO lead_events (lead_id, business_id, type, text, created_by)
                SELECT lead_id, business_id, 'PAYMENT', ?, 'Stripe' FROM changed
                """, p.refunded(), businessId, p.id(), p.refunded(),
                prefix(p.livemode()) + "refund " + StripeMoney.format(p.refunded(), p.currency()) + " of the payment "
                        + StripeMoney.format(p.amount(), p.currency()) + " from " + StripeMoney.day(p.paidAt()));
    }

    static String prefix(boolean livemode) {
        return livemode ? "Stripe: " : "Stripe (test): ";
    }

    private void keepUnmatched(long businessId, Payment p, String reason, Set<Long> candidates) {
        jdbc.update("""
                INSERT INTO stripe_unmatched_payment (business_id, stripe_id, livemode, reason, email, phone, payer_name,
                    amount_cents, refunded_cents, currency, description, paid_at, candidate_lead_ids)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (business_id, stripe_id) DO UPDATE SET reason = EXCLUDED.reason,
                    refunded_cents = EXCLUDED.refunded_cents, candidate_lead_ids = EXCLUDED.candidate_lead_ids
                """, businessId, p.id(), p.livemode(), reason, p.emails().stream().findFirst().orElse(null),
                p.phones().stream().findFirst().orElse(null), p.name(), p.amount(), p.refunded(), p.currency(),
                p.description(), Timestamp.from(p.paidAt()),
                candidates.isEmpty() ? null : candidates.stream().map(String::valueOf).collect(Collectors.joining(",")));
    }

    /** Email and phone (last 10 digits) of every lead of the business, each pointing at the person's lead card. */
    private record People(Map<String, Set<Long>> byEmail, Map<String, Set<Long>> byPhone) {
        Set<Long> match(Set<String> emails, Set<String> phones) {
            Set<Long> out = new LinkedHashSet<>();
            emails.forEach(e -> out.addAll(byEmail.getOrDefault(e, Set.of())));
            phones.forEach(p -> out.addAll(byPhone.getOrDefault(p, Set.of())));
            return out;
        }
    }

    private People people(long businessId) {
        People people = new People(new HashMap<>(), new HashMap<>());
        Map<String, Long> cards = new HashMap<>();
        // Ordered by age: the first row of a person is their lead card.
        jdbc.query("SELECT l.id, " + LeadFollowUpService.personKey("l") + " AS k, l.email, l.phone_number, "
                + "sc.email_address, sc.phone_number AS square_phone FROM lead_intake l "
                + "LEFT JOIN square_customer sc ON sc.business_id = l.business_id AND sc.square_customer_id = l.square_customer_id "
                + "WHERE l.business_id = ? AND l.outcome <> 'DUPLICATE' ORDER BY l.created_at, l.id", rs -> {
            long id = rs.getLong("id");
            long card = cards.computeIfAbsent(rs.getString("k"), k -> id);
            for (String email : new String[]{rs.getString("email"), rs.getString("email_address")}) {
                String e = email(email);
                if (e != null) people.byEmail().computeIfAbsent(e, k -> new LinkedHashSet<>()).add(card);
            }
            for (String phone : new String[]{rs.getString("phone_number"), rs.getString("square_phone")}) {
                String d = phone(phone);
                if (d != null) people.byPhone().computeIfAbsent(d, k -> new LinkedHashSet<>()).add(card);
            }
        }, businessId);
        return people;
    }

    static String email(String raw) {
        return raw == null || !raw.contains("@") ? null : raw.trim().toLowerCase(Locale.ROOT);
    }

    static String phone(String raw) {
        if (raw == null) return null;
        String digits = raw.replaceAll("\\D", "");
        return digits.length() < 10 ? null : digits.substring(digits.length() - 10);
    }

    private static void addEmail(Set<String> into, JsonNode n) {
        String e = n.isTextual() ? email(n.asText()) : null;
        if (e != null) into.add(e);
    }

    private static void addPhone(Set<String> into, JsonNode n) {
        String p = n.isTextual() ? phone(n.asText()) : null;
        if (p != null) into.add(p);
    }

    private static String first(JsonNode... nodes) {
        for (JsonNode n : nodes) {
            if (n != null && n.isTextual() && !n.asText().isBlank()) return n.asText().trim();
        }
        return null;
    }

    /** A Stripe reference is an id string, or the object itself when expanded. */
    static String idOf(JsonNode n) {
        if (n.isTextual()) return n.asText();
        return n.path("id").isTextual() ? n.path("id").asText() : null;
    }

    private static void optional(String what, List<String> warnings, Runnable read) {
        try {
            read.run();
        } catch (ResponseStatusException e) {
            warnings.add("Could not read " + what + ", so some payment names may be missing");
        }
    }

    /** Every object of a list endpoint, page by page. */
    private void each(String key, String path, Consumer<JsonNode> consumer) {
        String after = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            String url = path + (path.contains("?") ? "&" : "?") + "limit=100" + (after == null ? "" : "&starting_after=" + after);
            StripeApi.Response response = api.get(key, url);
            for (int retry = 1; response.status() == 429 && retry <= 3; retry++) {
                pause(retry * 1000L);
                response = api.get(key, url);
            }
            if (response.status() != 200) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, response.status() == 401 || response.status() == 403
                        ? "The Stripe key may not read " + path.split("\\?")[0]
                        : "Stripe did not answer. Run the import again, nothing is counted twice.");
            }
            JsonNode body;
            try {
                body = json.readTree(response.body());
            } catch (java.io.IOException e) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Stripe sent an unreadable answer");
            }
            JsonNode data = body.path("data");
            data.forEach(consumer);
            if (!body.path("has_more").asBoolean() || data.isEmpty()) return;
            after = data.get(data.size() - 1).path("id").asText();
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
