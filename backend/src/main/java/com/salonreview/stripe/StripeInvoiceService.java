package com.salonreview.stripe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.telegram.TelegramNotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Invoices of Academy students, made from the lead card and emailed by Stripe itself. The caller has already checked
 * that the lead belongs to the business. A live key can create things only while the owner's "Live invoices" switch is on.
 */
@Service
public class StripeInvoiceService {

    private static final Logger log = LoggerFactory.getLogger(StripeInvoiceService.class);

    public enum Kind { DEPOSIT, BALANCE, CUSTOM }

    public enum DiscountType { AMOUNT, PERCENT }

    /** What a Stripe invoice can offer. Apple Pay comes with "card"; Afterpay is not available on invoices. */
    public static final List<String> PAYMENT_METHODS = List.of("card", "link", "us_bank_account", "affirm", "klarna");
    public static final BigDecimal DEFAULT_DEPOSIT = BigDecimal.valueOf(1000);
    public static final int BALANCE_DAYS_BEFORE_START = 14;
    public static final int DEPOSIT_DAYS_TO_PAY = 3;
    private static final long MIN_CENTS = 50;
    private static final long MAX_CENTS = 10_000_000;
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");

    /**
     * What the lead card sends. {@code amount} is the custom amount; {@code tuition} and {@code deposit} are used for
     * the other kinds. {@code requestId}, {@code expectedTotalCents} and {@code confirmDuplicate} matter only when
     * creating.
     */
    public record Form(Kind kind, Long agreementId, String studentName, String studentEmail, String courseSlug,
                       String courseName, LocalDate startDate, BigDecimal tuition, BigDecimal deposit, BigDecimal amount,
                       DiscountType discountType, BigDecimal discountValue, String discountReason, LocalDate dueDate,
                       List<String> paymentMethods, String requestId, Long expectedTotalCents, Boolean confirmDuplicate) {
    }

    public record Line(String description, long amountCents) {
    }

    /** The invoice as the student will see it. */
    public record Preview(Kind kind, String studentName, String studentEmail, String courseName, List<Line> lines,
                          long discountCents, long totalCents, LocalDate dueDate, List<String> paymentMethods,
                          StripeConnectionService.Mode mode, String blocked, Invoice duplicate) {
    }

    public record Invoice(long id, Long agreementId, boolean livemode, Kind kind, String status, String studentName,
                          String studentEmail, String courseName, long amountCents, long discountCents,
                          String hostedUrl, LocalDate dueDate, boolean overdue, Instant sentAt, Instant paidAt,
                          String paymentMethods, String lastError, String createdBy, Instant createdAt) {
    }

    private static final String COLUMNS = "id, agreement_id, livemode, kind, status, student_name, student_email, "
            + "course_name, amount_cents, discount_cents, hosted_url, due_date, sent_at, paid_at, payment_methods, "
            + "last_error, created_by, created_at, business_id, lead_id, stripe_invoice_id, overdue_at";

    record Row(Invoice invoice, long businessId, long leadId, String stripeId, Instant overdueAt) {
    }

    private final JdbcTemplate jdbc;
    private final StripeConnectionService connections;
    private final StripeApi api;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();

    private final TelegramNotificationService telegram;
    private final String publicBaseUrl;

    @Autowired
    public StripeInvoiceService(JdbcTemplate jdbc, StripeConnectionService connections, StripeApi api,
                                TelegramNotificationService telegram,
                                @Value("${app.public-base-url}") String publicBaseUrl) {
        this(jdbc, connections, api, Clock.systemUTC(), telegram, publicBaseUrl);
    }

    StripeInvoiceService(JdbcTemplate jdbc, StripeConnectionService connections, StripeApi api, Clock clock,
                         TelegramNotificationService telegram, String publicBaseUrl) {
        this.telegram = telegram;
        this.publicBaseUrl = publicBaseUrl;
        this.jdbc = jdbc;
        this.connections = connections;
        this.api = api;
        this.clock = clock;
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(StripeMoney.ZONE));
    }

    /** Why nothing can be sent now: {@code NO_KEY}, {@code LIVE} or {@code null}. */
    public String blocked(long businessId) {
        if (connections.activeKey(businessId).isEmpty()) return "NO_KEY";
        var settings = connections.get(businessId);
        return settings.activeMode() == StripeConnectionService.Mode.LIVE && !settings.liveInvoicesEnabled() ? "LIVE" : null;
    }

    public List<Invoice> list(long businessId, long leadId) {
        return rows("business_id = ? AND lead_id = ? ORDER BY id DESC", businessId, leadId).stream()
                .map(Row::invoice).toList();
    }

    public Preview preview(long businessId, long leadId, Form form) {
        if (form == null || form.kind() == null) throw invalid("FORM", "Choose what the invoice is for");
        String name = text(form.studentName(), 100, "STUDENT_NAME", "Enter the student's name");
        String email = text(form.studentEmail(), 100, "STUDENT_EMAIL", "Enter the student's email");
        if (!EMAIL.matcher(email).matches()) throw invalid("STUDENT_EMAIL", "The email address is not valid");
        String course = text(form.courseName(), 150, "COURSE",
                form.kind() == Kind.CUSTOM ? "Enter what the invoice is for" : "Choose a course");
        if (form.agreementId() != null && !Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM agreements WHERE id = ? AND business_id = ? AND lead_id = ?)",
                Boolean.class, form.agreementId(), businessId, leadId))) {
            throw invalid("AGREEMENT", "This agreement belongs to another lead");
        }
        LocalDate today = today();
        String starts = form.startDate() == null ? "" : ", starts " + StripeMoney.day(
                form.startDate().atStartOfDay(StripeMoney.ZONE).toInstant());
        List<Line> lines = new ArrayList<>();
        long base;
        switch (form.kind()) {
            case DEPOSIT -> {
                base = cents(form.deposit() == null ? DEFAULT_DEPOSIT : form.deposit(), "DEPOSIT");
                lines.add(new Line("Deposit: " + course + starts, base));
            }
            case BALANCE -> {
                if (form.tuition() == null) throw invalid("TUITION", "Enter the tuition");
                base = cents(form.tuition(), "TUITION");
                long deposit = cents(form.deposit() == null ? DEFAULT_DEPOSIT : form.deposit(), "DEPOSIT");
                if (deposit > base) throw invalid("DEPOSIT", "The deposit cannot be more than the tuition");
                lines.add(new Line("Tuition: " + course + starts, base));
                if (deposit > 0) lines.add(new Line("Less deposit", -deposit));
            }
            default -> {
                if (form.amount() == null) throw invalid("AMOUNT", "Enter the amount");
                base = cents(form.amount(), "AMOUNT");
                lines.add(new Line(course + starts, base));
            }
        }
        long discount = 0;
        if (form.discountValue() != null && form.discountValue().signum() != 0) {
            if (form.discountValue().signum() < 0) throw invalid("DISCOUNT", "The discount cannot be negative");
            String reason = text(form.discountReason(), 100, "DISCOUNT_REASON", "Say what the discount is for");
            if (form.discountType() == DiscountType.PERCENT) {
                if (form.discountValue().compareTo(BigDecimal.valueOf(100)) >= 0) {
                    throw invalid("DISCOUNT", "The discount must be under 100%");
                }
                discount = BigDecimal.valueOf(base).multiply(form.discountValue())
                        .divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP).longValueExact();
                reason += " (" + form.discountValue().stripTrailingZeros().toPlainString() + "%)";
            } else {
                discount = cents(form.discountValue(), "DISCOUNT");
            }
            lines.add(new Line("Discount: " + reason, -discount));
        }
        long total = lines.stream().mapToLong(Line::amountCents).sum();
        if (total < MIN_CENTS) throw invalid("TOTAL", "The total must be more than zero");
        if (total > MAX_CENTS) throw invalid("TOTAL", "The total is too large");

        LocalDate due = form.dueDate() != null ? form.dueDate() : defaultDueDate(form.kind(), form.startDate(), today);
        if (due.isBefore(today) || due.isAfter(today.plusYears(1))) {
            throw invalid("DUE_DATE", "The due date must be today or later");
        }
        List<String> methods = form.paymentMethods() == null ? PAYMENT_METHODS
                : PAYMENT_METHODS.stream().filter(form.paymentMethods()::contains).toList();
        if (methods.isEmpty()) throw invalid("PAYMENT_METHODS", "Choose at least one way to pay");
        return new Preview(form.kind(), name, email, course, lines, discount, total, due, methods,
                connections.get(businessId).activeMode(), blocked(businessId),
                duplicate(businessId, leadId, form, course));
    }

    /** The balance is due 14 days before the course, or at once when the course is closer than that. */
    static LocalDate defaultDueDate(Kind kind, LocalDate start, LocalDate today) {
        if (kind == Kind.BALANCE && start != null) {
            LocalDate due = start.minusDays(BALANCE_DAYS_BEFORE_START);
            return due.isBefore(today) ? today : due;
        }
        LocalDate due = today.plusDays(DEPOSIT_DAYS_TO_PAY);
        return start != null && due.isAfter(start) && !start.isBefore(today) ? start : due;
    }

    /** An invoice of the same kind for the same agreement (or course) that is still open or already paid. */
    private Invoice duplicate(long businessId, long leadId, Form form, String course) {
        return list(businessId, leadId).stream()
                .filter(i -> i.kind() == form.kind() && ("OPEN".equals(i.status()) || "PAID".equals(i.status())))
                .filter(i -> form.agreementId() != null && i.agreementId() != null
                        ? form.agreementId().equals(i.agreementId()) : course.equalsIgnoreCase(i.courseName()))
                .findFirst().orElse(null);
    }

    /** Creates the invoice in Stripe, finalizes it and has Stripe email it. The same request id creates once. */
    public Invoice create(long businessId, long leadId, Form form, String by) {
        String requestId = form == null ? null : form.requestId();
        if (requestId == null || !requestId.matches("[A-Za-z0-9-]{8,64}")) throw invalid("FORM", "Open the preview again");
        Row repeated = rows("business_id = ? AND request_id = ?", businessId, requestId).stream().findFirst().orElse(null);
        if (repeated != null) {
            if (repeated.leadId() != leadId || "CREATING".equals(repeated.invoice().status())) throw busy();
            return repeated.invoice();
        }
        Preview p = preview(businessId, leadId, form);
        String key = writeKey(businessId);
        if (form.expectedTotalCents() == null || form.expectedTotalCents() != p.totalCents()) {
            throw new StripeInvoiceException(HttpStatus.CONFLICT, "CHANGED", "The total changed. Check the preview again.");
        }
        if (p.duplicate() != null && !Boolean.TRUE.equals(form.confirmDuplicate())) {
            throw new StripeInvoiceException(HttpStatus.CONFLICT, "DUPLICATE",
                    "An invoice like this already exists for this student. Confirm to send one more.");
        }
        boolean live = connections.get(businessId).activeMode() == StripeConnectionService.Mode.LIVE;
        long id;
        try {
            id = jdbc.queryForObject("""
                    INSERT INTO stripe_invoice (business_id, lead_id, agreement_id, request_id, livemode, kind, status,
                        student_name, student_email, course_name, amount_cents, discount_cents, discount_reason,
                        payment_methods, due_date, created_by, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'CREATING', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                    """, Long.class, businessId, leadId, form.agreementId(), requestId, live, p.kind().name(), p.studentName(),
                    p.studentEmail(), p.courseName(), p.totalCents(), p.discountCents(),
                    p.discountCents() > 0 ? form.discountReason().trim() : null, String.join(",", p.paymentMethods()),
                    Date.valueOf(p.dueDate()), by, now());
        } catch (DuplicateKeyException e) {
            throw busy();
        }
        String invoiceId = null;
        // Stripe replays the first answer for a repeated idempotency key, so each attempt (row) has its own: a retry
        // after a failure must not get the deleted draft or the old error back.
        String attempt = requestId + "-" + id;
        try {
            String customer = customer(key, leadId, p, attempt);
            String product = product(key, form.courseSlug(), p.courseName(), attempt);
            invoiceId = draft(key, businessId, leadId, form.agreementId(), customer, p, attempt).path("id").asText();
            jdbc.update("UPDATE stripe_invoice SET stripe_invoice_id = ? WHERE id = ?", invoiceId, id);
            int n = 0;
            for (Line line : p.lines()) {
                addLine(key, customer, invoiceId, product, line, attempt + "-line-" + n++);
            }
            long total = ok(api.get(key, "/v1/invoices/" + invoiceId), "read the invoice").path("total").asLong();
            if (total != p.totalCents()) {
                throw new StripeInvoiceException(HttpStatus.BAD_GATEWAY, "STRIPE", "Stripe calculated "
                        + StripeMoney.format(total, "usd") + " instead of " + StripeMoney.format(p.totalCents(), "usd")
                        + ". Nothing was sent.");
            }
            JsonNode finalized = ok(api.post(key, "/v1/invoices/" + invoiceId + "/finalize",
                    Map.of("auto_advance", "false"), attempt + "-finalize"), "finalize the invoice");
            jdbc.update("UPDATE stripe_invoice SET status = 'OPEN', hosted_url = ? WHERE id = ?",
                    textOrNull(finalized.path("hosted_invoice_url")), id);
        } catch (RuntimeException e) {
            discard(key, id, invoiceId);
            throw e;
        }
        event(businessId, leadId, live, "invoice created: " + describe(p.kind(), p.courseName(), p.totalCents()), by);
        try {
            deliver(key, id, attempt + "-send", by);
        } catch (StripeInvoiceException e) {
            jdbc.update("UPDATE stripe_invoice SET last_error = ? WHERE id = ?", "Created but not sent: " + e.getMessage(), id);
        }
        return require(businessId, leadId, id).invoice();
    }

    /** Sends the open invoice's email again (or for the first time when sending failed). */
    public Invoice send(long businessId, long leadId, long id, String by) {
        Row row = require(businessId, leadId, id);
        String key = writeKey(businessId);
        requireOpen(row);
        // One send a minute per invoice, however many times the button is pressed.
        deliver(key, id, "send-" + id + "-" + clock.instant().getEpochSecond() / 60, by);
        return require(businessId, leadId, id).invoice();
    }

    private void deliver(String key, long id, String idempotencyKey, String by) {
        Row row = rows("id = ?", id).get(0);
        ok(api.post(key, "/v1/invoices/" + row.stripeId() + "/send", Map.of(), idempotencyKey), "send the invoice");
        jdbc.update("UPDATE stripe_invoice SET sent_at = ?, last_error = NULL WHERE id = ?", now(), id);
        event(row.businessId(), row.leadId(), row.invoice().livemode(), "invoice sent to " + row.invoice().studentEmail()
                + ": " + describe(row.invoice().kind(), row.invoice().courseName(), row.invoice().amountCents())
                + ", due " + row.invoice().dueDate(), by);
    }

    public Invoice voidInvoice(long businessId, long leadId, long id, String by) {
        Row row = require(businessId, leadId, id);
        if ("VOID".equals(row.invoice().status())) return row.invoice();
        String key = writeKey(businessId);
        requireOpen(row);
        StripeApi.Response response = api.post(key, "/v1/invoices/" + row.stripeId() + "/void", Map.of(), null);
        if (response.status() != 200) {
            // It may have been paid or voided a moment ago.
            sync(key, row);
            Invoice current = require(businessId, leadId, id).invoice();
            if ("PAID".equals(current.status())) {
                throw new StripeInvoiceException(HttpStatus.CONFLICT, "PAID", "The student has just paid this invoice");
            }
            if (!"VOID".equals(current.status())) ok(response, "void the invoice");
            return current;
        }
        if (jdbc.update("UPDATE stripe_invoice SET status = 'VOID' WHERE id = ? AND status = 'OPEN'", id) > 0) {
            event(businessId, leadId, row.invoice().livemode(), "invoice voided: "
                    + describe(row.invoice().kind(), row.invoice().courseName(), row.invoice().amountCents()), by);
        }
        return require(businessId, leadId, id).invoice();
    }

    /** Asks Stripe where the invoice stands now (read only). */
    public Invoice refresh(long businessId, long leadId, long id) {
        Row row = require(businessId, leadId, id);
        if (row.stripeId() != null) sync(readKey(businessId, row), row);
        return require(businessId, leadId, id).invoice();
    }

    private String readKey(long businessId, Row row) {
        String key = connections.activeKey(businessId).orElseThrow(() -> noKey());
        boolean live = connections.get(businessId).activeMode() == StripeConnectionService.Mode.LIVE;
        if (live != row.invoice().livemode()) {
            throw new StripeInvoiceException(HttpStatus.CONFLICT, "OTHER_MODE",
                    "This invoice was made in the other mode. Switch the mode in Stripe settings.");
        }
        return key;
    }

    /** Moves the row to what Stripe says; each change writes its timeline entry once. */
    void sync(String key, Row row) {
        JsonNode invoice = ok(api.get(key, "/v1/invoices/" + row.stripeId()), "read the invoice");
        apply(row, invoice);
    }

    private void apply(Row row, JsonNode invoice) {
        String what = describe(row.invoice().kind(), row.invoice().courseName(), row.invoice().amountCents());
        boolean live = row.invoice().livemode();
        switch (invoice.path("status").asText()) {
            case "paid" -> {
                long at = invoice.path("status_transitions").path("paid_at").asLong();
                Instant paidAt = at > 0 ? Instant.ofEpochSecond(at) : clock.instant();
                if (jdbc.update("UPDATE stripe_invoice SET status = 'PAID', paid_at = ?, last_error = NULL "
                        + "WHERE id = ? AND status <> 'PAID'", Timestamp.from(paidAt), row.invoice().id()) > 0) {
                    event(row.businessId(), row.leadId(), live, "invoice paid: " + what, "Stripe");
                    paid(row);
                }
            }
            case "void" -> {
                if (jdbc.update("UPDATE stripe_invoice SET status = 'VOID' WHERE id = ? AND status = 'OPEN'",
                        row.invoice().id()) > 0) {
                    event(row.businessId(), row.leadId(), live, "invoice voided: " + what, "Stripe");
                }
            }
            case "uncollectible" -> jdbc.update("UPDATE stripe_invoice SET status = 'UNCOLLECTIBLE' WHERE id = ? "
                    + "AND status = 'OPEN'", row.invoice().id());
            case "open" -> {
                if (row.invoice().dueDate().isBefore(today()) && jdbc.update("UPDATE stripe_invoice SET overdue_at = ? "
                        + "WHERE id = ? AND status = 'OPEN' AND overdue_at IS NULL", now(), row.invoice().id()) > 0) {
                    event(row.businessId(), row.leadId(), live, "invoice overdue: " + what, "Stripe");
                }
            }
            default -> {
            }
        }
    }

    /** Runs once when an invoice turns paid. */
    private void paid(Row row) {
        String test = row.invoice().livemode() ? "" : "[TEST] ";
        telegram.sendHtmlAlert(row.businessId(), test + "💵 <b>Paid</b>: "
                        + TelegramNotificationService.escapeHtml(row.invoice().studentName()) + ", "
                        + StripeMoney.format(row.invoice().amountCents(), "usd") + ", "
                        + TelegramNotificationService.escapeHtml(row.invoice().courseName()),
                "Open lead", publicBaseUrl + "/admin/leads/" + row.leadId() + "?business=" + row.businessId());
    }

    /** An invoice event from a signed webhook. Invoices made outside the app are ignored. */
    void webhook(long businessId, String type, JsonNode invoice) {
        Row row = rows("business_id = ? AND stripe_invoice_id = ?", businessId, invoice.path("id").asText())
                .stream().findFirst().orElse(null);
        if (row == null || "CREATING".equals(row.invoice().status())) return;
        if ("invoice.payment_failed".equals(type) && "open".equals(invoice.path("status").asText())) {
            event(businessId, row.leadId(), row.invoice().livemode(), "invoice payment failed: "
                    + describe(row.invoice().kind(), row.invoice().courseName(), row.invoice().amountCents()), "Stripe");
        }
        if ("invoice.sent".equals(type)) {
            jdbc.update("UPDATE stripe_invoice SET sent_at = ?, last_error = NULL WHERE id = ? AND sent_at IS NULL",
                    now(), row.invoice().id());
        }
        apply(row, invoice);
    }

    /** The safety net behind the webhook: every open invoice is read from Stripe, and half-made ones are cleared. */
    public void pollOpen() {
        List<Row> stale = rows("status = 'CREATING' AND created_at < ?",
                Timestamp.from(clock.instant().minusSeconds(900)));
        for (Row row : stale) {
            try {
                finishStale(row);
            } catch (RuntimeException e) {
                log.warn("Half-made Stripe invoice {} not cleared: {}", row.invoice().id(), e.getMessage());
            }
        }
        for (Row row : rows("status = 'OPEN' ORDER BY business_id, id")) {
            try {
                sync(readKey(row.businessId(), row), row);
            } catch (StripeInvoiceException e) {
                if (!"OTHER_MODE".equals(e.code())) {
                    log.warn("Stripe status check failed for invoice {}: {}", row.invoice().id(), e.getMessage());
                }
            } catch (RuntimeException e) {
                log.warn("Stripe status check failed for invoice {}: {}", row.invoice().id(), e.toString());
            }
        }
    }

    /** A creation that stopped halfway: a draft is deleted; one that was already finalized is kept as open. */
    private void finishStale(Row row) {
        if (row.stripeId() != null) {
            String key = readKey(row.businessId(), row);
            JsonNode invoice = ok(api.get(key, "/v1/invoices/" + row.stripeId()), "read the invoice");
            if (!"draft".equals(invoice.path("status").asText())) {
                jdbc.update("UPDATE stripe_invoice SET status = 'OPEN', hosted_url = ?, last_error = ? WHERE id = ?",
                        textOrNull(invoice.path("hosted_invoice_url")), "Check that the student got the email",
                        row.invoice().id());
                return;
            }
            discard(key, row.invoice().id(), row.stripeId());
            return;
        }
        jdbc.update("DELETE FROM stripe_invoice WHERE id = ? AND status = 'CREATING'", row.invoice().id());
    }

    private String writeKey(long businessId) {
        String key = connections.activeKey(businessId).orElseThrow(() -> noKey());
        // A live key may change things only while the owner's switch is on; the gate in StripeApi refuses it otherwise.
        api.setLiveWrites(key, connections.liveInvoicesEnabled(businessId));
        return key;
    }

    private static void requireOpen(Row row) {
        if (!"OPEN".equals(row.invoice().status())) {
            throw new StripeInvoiceException(HttpStatus.CONFLICT, "NOT_OPEN", "This invoice is not open");
        }
    }

    /** The customer with this email, preferring the one made for this lead; else a new one. */
    private String customer(String key, long leadId, Preview p, String requestId) {
        JsonNode found = ok(api.get(key, "/v1/customers?limit=100&email="
                + URLEncoder.encode(p.studentEmail(), StandardCharsets.UTF_8)), "look up the customer").path("data");
        for (JsonNode c : found) {
            if (String.valueOf(leadId).equals(c.path("metadata").path("lead_id").asText())) return c.path("id").asText();
        }
        if (!found.isEmpty()) return found.get(0).path("id").asText();
        return ok(api.post(key, "/v1/customers", Map.of("email", p.studentEmail(), "name", p.studentName(),
                "metadata[lead_id]", String.valueOf(leadId)), requestId + "-customer"), "create the customer")
                .path("id").asText();
    }

    /** One product per course, with an id made from the course, so it is found without searching. */
    private String product(String key, String slug, String courseName, String requestId) {
        String source = slug == null || slug.isBlank() ? "custom" : slug;
        String id = "academy_" + source.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "-");
        StripeApi.Response existing = api.get(key, "/v1/products/" + id);
        if (existing.status() == 200) return id;
        if (existing.status() != 404) ok(existing, "read the product");
        String name = "custom".equals(source) ? "Academy payment" : courseName;
        ok(api.post(key, "/v1/products", Map.of("id", id, "name", name, "metadata[course_slug]", source),
                requestId + "-product"), "create the product");
        return id;
    }

    private JsonNode draft(String key, long businessId, long leadId, Long agreementId, String customer, Preview p,
                           String requestId) {
        // Stripe wants a moment in the future: the end of the due day in the salon's time zone.
        long dueAt = p.dueDate().plusDays(1).atStartOfDay(StripeMoney.ZONE).toEpochSecond() - 1;
        Map<String, String> form = new LinkedHashMap<>();
        form.put("customer", customer);
        form.put("collection_method", "send_invoice");
        form.put("due_date", String.valueOf(dueAt));
        form.put("auto_advance", "false");
        form.put("pending_invoice_items_behavior", "exclude");
        form.put("metadata[business_id]", String.valueOf(businessId));
        form.put("metadata[lead_id]", String.valueOf(leadId));
        form.put("metadata[kind]", p.kind().name());
        if (agreementId != null) form.put("metadata[agreement_id]", String.valueOf(agreementId));
        for (int i = 0; i < p.paymentMethods().size(); i++) {
            form.put("payment_settings[payment_method_types][" + i + "]", p.paymentMethods().get(i));
        }
        return ok(api.post(key, "/v1/invoices", form, requestId + "-invoice"), "create the invoice");
    }

    private void addLine(String key, String customer, String invoiceId, String product, Line line, String idempotencyKey) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("customer", customer);
        form.put("invoice", invoiceId);
        form.put("description", line.description());
        if (line.amountCents() > 0) {
            form.put("price_data[currency]", "usd");
            form.put("price_data[product]", product);
            form.put("price_data[unit_amount]", String.valueOf(line.amountCents()));
        } else {
            form.put("currency", "usd");
            form.put("amount", String.valueOf(line.amountCents()));
        }
        ok(api.post(key, "/v1/invoiceitems", form, idempotencyKey), "add a line to the invoice");
    }

    /**
     * Removes what a failed creation left behind: the draft in Stripe and our row. When the draft cannot be deleted
     * (it may have been finalized without us hearing), the row stays for {@link #pollOpen} to sort out.
     */
    private void discard(String key, long id, String invoiceId) {
        if (invoiceId != null) {
            StripeApi.Response deleted = api.delete(key, "/v1/invoices/" + invoiceId);
            if (deleted.status() != 200) {
                log.warn("Stripe draft invoice {} was not deleted ({})", invoiceId, deleted.status());
                return;
            }
        }
        jdbc.update("DELETE FROM stripe_invoice WHERE id = ? AND status = 'CREATING'", id);
    }

    private JsonNode ok(StripeApi.Response response, String what) {
        try {
            if (response.status() == 200) return json.readTree(response.body());
            String reason = response.status() == 0 ? "no answer"
                    : json.readTree(response.body()).path("error").path("message").asText("status " + response.status());
            throw new StripeInvoiceException(HttpStatus.BAD_GATEWAY, "STRIPE", "Stripe could not " + what + ": " + reason);
        } catch (java.io.IOException e) {
            throw new StripeInvoiceException(HttpStatus.BAD_GATEWAY, "STRIPE", "Stripe could not " + what);
        }
    }

    static String describe(Kind kind, String course, long cents) {
        String name = switch (kind) {
            case DEPOSIT -> "deposit";
            case BALANCE -> "balance";
            case CUSTOM -> "amount";
        };
        return name + " " + StripeMoney.format(cents, "usd") + ", " + course;
    }

    void event(long businessId, long leadId, boolean livemode, String text, String by) {
        jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'PAYMENT', ?, ?)",
                leadId, businessId, StripeHistoryService.prefix(livemode) + text, by);
    }

    private Row require(long businessId, long leadId, long id) {
        return rows("business_id = ? AND lead_id = ? AND id = ?", businessId, leadId, id).stream().findFirst()
                .orElseThrow(() -> new StripeInvoiceException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such invoice"));
    }

    private List<Row> rows(String where, Object... args) {
        return jdbc.query("SELECT " + COLUMNS + " FROM stripe_invoice WHERE " + where, rowMapper(), args);
    }

    private RowMapper<Row> rowMapper() {
        LocalDate today = today();
        return (rs, i) -> {
            LocalDate due = rs.getDate("due_date").toLocalDate();
            String status = rs.getString("status");
            Invoice invoice = new Invoice(rs.getLong("id"), rs.getObject("agreement_id", Long.class),
                    rs.getBoolean("livemode"), Kind.valueOf(rs.getString("kind")), status, rs.getString("student_name"),
                    rs.getString("student_email"), rs.getString("course_name"), rs.getLong("amount_cents"),
                    rs.getLong("discount_cents"), rs.getString("hosted_url"), due,
                    "OPEN".equals(status) && due.isBefore(today), instant(rs.getTimestamp("sent_at")),
                    instant(rs.getTimestamp("paid_at")), rs.getString("payment_methods"), rs.getString("last_error"),
                    rs.getString("created_by"), instant(rs.getTimestamp("created_at")));
            return new Row(invoice, rs.getLong("business_id"), rs.getLong("lead_id"), rs.getString("stripe_invoice_id"),
                    instant(rs.getTimestamp("overdue_at")));
        };
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }

    private static long cents(BigDecimal value, String code) {
        if (value.signum() < 0 || value.compareTo(BigDecimal.valueOf(MAX_CENTS / 100)) > 0
                || value.stripTrailingZeros().scale() > 2) {
            throw invalid(code, "Enter a valid amount");
        }
        return value.movePointRight(2).longValueExact();
    }

    private static String text(String value, int max, String code, String message) {
        String v = value == null ? "" : value.trim().replaceAll("\\s+", " ");
        if (v.isEmpty() || v.length() > max) throw invalid(code, message);
        return v;
    }

    private static String textOrNull(JsonNode n) {
        return n.isTextual() ? n.asText() : null;
    }

    private static StripeInvoiceException invalid(String code, String message) {
        return new StripeInvoiceException(HttpStatus.BAD_REQUEST, code, message);
    }

    private static StripeInvoiceException busy() {
        return new StripeInvoiceException(HttpStatus.CONFLICT, "BUSY", "This invoice is being created right now");
    }

    private static StripeInvoiceException noKey() {
        return new StripeInvoiceException(HttpStatus.CONFLICT, "NO_KEY", "Save a Stripe key first");
    }
}
