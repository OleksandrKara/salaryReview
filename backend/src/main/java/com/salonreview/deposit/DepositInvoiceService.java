package com.salonreview.deposit;

import com.salonreview.square.DepositInvoice;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Sends the PMU deposit as a Square invoice from the app: the same order (the "Deposit" item at the chosen price) and
 * the same email invoice the managers make by hand in Square, due the day it is sent, payable by card or bank, with
 * Square's own reminders to the client. Everything is kept in {@code deposit_invoice} so the screens and the manager
 * reminders see it.
 */
@Service
public class DepositInvoiceService {

    private static final Logger log = LoggerFactory.getLogger(DepositInvoiceService.class);
    private static final ZoneId ZONE = ZoneId.of("America/Los_Angeles");

    public static final long MIN_CENTS = 1_000;
    public static final long MAX_CENTS = 100_000;
    public static final long DEFAULT_CENTS = 10_000;
    public static final List<Long> CHIPS = List.of(5_000L, 10_000L, 20_000L);

    public record Send(long amountCents, String email, String requestId, boolean confirmDuplicate) {}

    public record Invoice(long id, String squareInvoiceId, String number, String status, long amountCents, long paidCents,
                          String dueDate, String createdAt, String publicUrl, String origin, String lastError,
                          String remindedThreeDaysAt, String remindedOneDayAt) {}

    public record Appointment(String startAt, boolean threeDayReminder, String threeDayDate, String oneDayDate) {}

    public record Panel(String blocked, String name, String email, boolean hasSquareCustomer, long defaultCents,
                        List<Long> chips, Appointment appointment, List<Invoice> invoices) {}

    private final JdbcTemplate jdbc;
    private final SquareClientProvider squares;
    private final Clock clock;
    private final Set<Long> businessIds;

    @org.springframework.beans.factory.annotation.Autowired
    public DepositInvoiceService(JdbcTemplate jdbc, SquareClientProvider squares,
                                 @Value("${app.deposit-invoice.business-ids:2}") List<Long> businessIds) {
        this(jdbc, squares, Clock.systemUTC(), Set.copyOf(businessIds));
    }

    DepositInvoiceService(JdbcTemplate jdbc, SquareClientProvider squares, Clock clock, Set<Long> businessIds) {
        this.jdbc = jdbc;
        this.squares = squares;
        this.clock = clock;
        this.businessIds = businessIds;
    }

    public boolean enabled(long businessId) {
        return businessIds.contains(businessId);
    }

    public Set<Long> businesses() {
        return businessIds;
    }

    // ---- reading ----

    public Panel panel(long businessId, long leadId, String leadName, String leadEmail, String squareCustomerId) {
        String blocked = null;
        SquareClient square = null;
        String email = leadEmail;
        String name = leadName;
        try {
            square = squares.forBusiness(businessId);
            if (square.depositVariationId().isEmpty()) blocked = "NO_DEPOSIT_ITEM";
        } catch (RuntimeException e) {
            blocked = "NO_SQUARE";
        }
        if (blocked == null && squareCustomerId != null) {
            try {
                var c = square.customerById(squareCustomerId);
                if (c.isPresent()) {
                    if (c.get().emailAddress() != null && !c.get().emailAddress().isBlank()) email = c.get().emailAddress();
                    String full = ((c.get().givenName() == null ? "" : c.get().givenName()) + " "
                            + (c.get().familyName() == null ? "" : c.get().familyName())).trim();
                    if (!full.isEmpty()) name = full;
                }
            } catch (RuntimeException e) {
                log.warn("Customer lookup for the deposit panel failed: {}", e.toString());
            }
            syncCustomer(businessId, leadId, square, squareCustomerId);
        }
        Instant next = squareCustomerId == null ? null : nextAppointment(businessId, squareCustomerId);
        Appointment appt = null;
        if (next != null) {
            Instant now = clock.instant();
            boolean three = DepositReminderPlan.hasThreeDayReminder(now, next);
            appt = new Appointment(next.toString(), three,
                    three ? DepositReminderPlan.threeDaysBefore(next).atZone(ZONE).toLocalDate().toString() : null,
                    DepositReminderPlan.oneDayBefore(next).atZone(ZONE).toLocalDate().toString());
        }
        return new Panel(blocked, name, email, squareCustomerId != null, DEFAULT_CENTS, CHIPS, appt,
                squareCustomerId == null ? List.of() : invoices(businessId, squareCustomerId));
    }

    /** Brings this client's rows up to date with Square (status, paid amount), including invoices made by hand. */
    void syncCustomer(long businessId, long leadId, SquareClient square, String customerId) {
        try {
            for (DepositInvoice inv : square.depositInvoicesForCustomer(customerId)) {
                upsert(businessId, inv, leadId, "SQUARE", null, square);
            }
        } catch (RuntimeException e) {
            log.warn("Could not refresh deposit invoices of {}: {}", customerId, e.toString());
        }
    }

    public List<Invoice> invoices(long businessId, String customerId) {
        return jdbc.query("SELECT id, square_invoice_id, invoice_number, status, amount_cents, paid_cents, due_date, "
                        + "invoice_created_at, public_url, origin, last_error, reminded_3d_at, reminded_1d_at FROM deposit_invoice "
                        + "WHERE business_id = ? AND square_customer_id = ? AND COALESCE(is_deposit, true) AND status <> 'CREATING' "
                        + "ORDER BY COALESCE(invoice_created_at, created_at) DESC LIMIT 10",
                (rs, i) -> new Invoice(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getLong(6),
                        str(rs.getDate(7)), str(rs.getTimestamp(8)), rs.getString(9), rs.getString(10), rs.getString(11),
                        str(rs.getTimestamp(12)), str(rs.getTimestamp(13))), businessId, customerId);
    }

    private static String str(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp t) return t.toInstant().toString();
        return o.toString();
    }

    Instant nextAppointment(long businessId, String customerId) {
        List<String> ids = new ArrayList<>(List.of(customerId));
        ids.addAll(jdbc.queryForList("SELECT old_id FROM square_customer_alias WHERE business_id = ? AND current_id = ?", String.class, businessId, customerId));
        String in = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(businessId);
        args.addAll(ids);
        args.add(Timestamp.from(clock.instant()));
        Timestamp t = jdbc.queryForObject("SELECT min(start_at) FROM square_booking WHERE business_id = ? AND square_customer_id IN (" + in
                + ") AND status IN ('ACCEPTED', 'PENDING') AND start_at > ?", Timestamp.class, args.toArray());
        return t == null ? null : t.toInstant();
    }

    // ---- sending ----

    public Invoice send(long businessId, long leadId, String squareCustomerId, String leadEmail, Send req, String by) {
        if (!enabled(businessId)) throw bad(HttpStatus.CONFLICT, "Deposit invoices are not switched on for this business");
        if (squareCustomerId == null || squareCustomerId.isBlank()) {
            throw bad(HttpStatus.CONFLICT, "This lead has no Square profile yet. Match it on the lead card first");
        }
        if (req == null || req.requestId() == null || !req.requestId().matches("[A-Za-z0-9-]{8,64}")) throw bad(HttpStatus.BAD_REQUEST, "Open the form again");
        if (req.amountCents() < MIN_CENTS || req.amountCents() > MAX_CENTS) throw bad(HttpStatus.BAD_REQUEST, "The deposit must be between $10 and $1,000");
        SquareClient square = squares.forBusiness(businessId);

        Optional<Long> repeated = jdbc.query("SELECT id FROM deposit_invoice WHERE business_id = ? AND request_id = ?",
                rs -> rs.next() ? Optional.of(rs.getLong(1)) : Optional.empty(), businessId, req.requestId());
        if (repeated.isPresent()) return byId(businessId, repeated.get());

        syncCustomer(businessId, leadId, square, squareCustomerId);
        boolean open = invoices(businessId, squareCustomerId).stream().anyMatch(i -> "UNPAID".equals(i.status()) || "PARTIALLY_PAID".equals(i.status()));
        if (open && !req.confirmDuplicate()) {
            throw bad(HttpStatus.CONFLICT, "A deposit invoice is already waiting for payment. Confirm to send one more");
        }

        String variation = square.depositVariationId().orElseThrow(() -> bad(HttpStatus.CONFLICT, "There is no \"Deposit\" item in Square"));
        var customer = square.customerById(squareCustomerId);
        String email = customer.map(SquareClient.Customer::emailAddress).filter(e -> e != null && !e.isBlank()).orElse(null);
        if (email == null) {
            String typed = req.email() == null ? "" : req.email().trim();
            if (!typed.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) throw bad(HttpStatus.BAD_REQUEST, "Enter the client's email");
            square.setCustomerEmail(squareCustomerId, typed);
            email = typed;
        }

        long id;
        try {
            id = jdbc.queryForObject("INSERT INTO deposit_invoice (business_id, lead_id, request_id, square_customer_id, origin, status, "
                            + "amount_cents, recipient_email, created_by) VALUES (?, ?, ?, ?, 'APP', 'CREATING', ?, ?, ?) RETURNING id",
                    Long.class, businessId, leadId, req.requestId(), squareCustomerId, req.amountCents(), email, by);
        } catch (DuplicateKeyException e) {
            throw bad(HttpStatus.CONFLICT, "This invoice is already being sent");
        }
        String key = req.requestId();
        String orderId = null;
        DepositInvoice draft = null;
        try {
            orderId = square.createDepositOrder(squareCustomerId, variation, req.amountCents(), key + "-order");
            LocalDate due = LocalDate.now(clock.withZone(ZONE));
            draft = square.createInvoice(orderId, squareCustomerId, due, key + "-invoice");
            DepositInvoice sent = square.publishInvoice(draft.id(), draft.version(), key + "-publish");
            jdbc.update("UPDATE deposit_invoice SET square_order_id = ?, square_invoice_id = ?, invoice_number = ?, status = ?, due_date = ?, "
                            + "public_url = ?, invoice_created_at = ?, recipient_name = ? WHERE id = ?",
                    orderId, sent.id(), sent.number(), sent.status(), java.sql.Date.valueOf(due), sent.publicUrl(),
                    sent.createdAt() == null ? Timestamp.from(clock.instant()) : Timestamp.from(Instant.parse(sent.createdAt())), sent.recipientName(), id);
        } catch (RuntimeException e) {
            log.warn("Deposit invoice for lead {} failed: {}", leadId, e.toString());
            if (draft != null) {
                try {
                    square.cancelInvoice(draft.id(), draft.version());
                } catch (RuntimeException ignore) {
                    // a draft that stays is harmless: nothing was sent
                }
            }
            jdbc.update("UPDATE deposit_invoice SET status = 'FAILED', last_error = ? WHERE id = ?", message(e), id);
            throw bad(HttpStatus.BAD_GATEWAY, "Square did not accept the invoice: " + message(e) + ". Nothing was sent to the client.");
        }
        event(businessId, leadId, "deposit invoice sent to " + email + ": $" + cents(req.amountCents()), by);
        return byId(businessId, id);
    }

    public Invoice cancel(long businessId, long leadId, long rowId, String by) {
        Invoice row = byId(businessId, rowId);
        if (row.squareInvoiceId() == null) throw bad(HttpStatus.CONFLICT, "This invoice was never sent");
        SquareClient square = squares.forBusiness(businessId);
        DepositInvoice live = square.invoiceById(row.squareInvoiceId()).orElseThrow(() -> bad(HttpStatus.NOT_FOUND, "Square has no such invoice"));
        if (!live.unpaid()) throw bad(HttpStatus.CONFLICT, "Only an invoice that is waiting for payment can be cancelled");
        DepositInvoice done = square.cancelInvoice(live.id(), live.version());
        jdbc.update("UPDATE deposit_invoice SET status = ? WHERE id = ?", done.status(), rowId);
        event(businessId, leadId, "deposit invoice " + row.number() + " cancelled", by);
        return byId(businessId, rowId);
    }

    // ---- shared with the reminder service ----

    /** Creates or updates the row of a Square invoice; works out once whether it is a deposit. */
    void upsert(long businessId, DepositInvoice inv, Long leadId, String origin, String by, SquareClient square) {
        Timestamp created = inv.createdAt() == null ? null : Timestamp.from(Instant.parse(inv.createdAt()));
        int n = jdbc.update("UPDATE deposit_invoice SET status = ?, amount_cents = ?, paid_cents = ?, due_date = ?, public_url = ?, "
                        + "invoice_number = ?, recipient_email = COALESCE(?, recipient_email), recipient_name = COALESCE(?, recipient_name), "
                        + "invoice_created_at = COALESCE(invoice_created_at, ?), square_customer_id = COALESCE(square_customer_id, ?), last_seen_at = ? "
                        + "WHERE business_id = ? AND square_invoice_id = ?",
                inv.status(), inv.amountCents(), inv.paidCents(), inv.dueDate() == null ? null : java.sql.Date.valueOf(inv.dueDate()),
                inv.publicUrl(), inv.number(), inv.recipientEmail(), inv.recipientName(), created, inv.customerId(),
                Timestamp.from(clock.instant()), businessId, inv.id());
        if (n > 0) return;
        Boolean deposit = null;
        if (inv.unpaid() && inv.orderId() != null) {
            try {
                deposit = square.orderLineNames(inv.orderId()).stream().anyMatch(l -> l.toLowerCase().contains("deposit"));
            } catch (RuntimeException e) {
                log.warn("Could not read the order of invoice {}: {}", inv.id(), e.toString());
            }
        } else if (!inv.unpaid()) {
            deposit = inv.orderId() == null ? null : tryDeposit(square, inv.orderId());
        }
        try {
            jdbc.update("INSERT INTO deposit_invoice (business_id, lead_id, square_invoice_id, square_order_id, square_customer_id, invoice_number, origin, "
                            + "is_deposit, status, amount_cents, paid_cents, due_date, public_url, recipient_email, recipient_name, created_by, invoice_created_at, last_seen_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    businessId, leadId, inv.id(), inv.orderId(), inv.customerId(), inv.number(), origin, deposit, inv.status(), inv.amountCents(),
                    inv.paidCents(), inv.dueDate() == null ? null : java.sql.Date.valueOf(inv.dueDate()), inv.publicUrl(), inv.recipientEmail(),
                    inv.recipientName(), by, created, Timestamp.from(clock.instant()));
        } catch (DuplicateKeyException ignore) {
            // another run inserted it first
        }
    }

    private Boolean tryDeposit(SquareClient square, String orderId) {
        try {
            return square.orderLineNames(orderId).stream().anyMatch(l -> l.toLowerCase().contains("deposit"));
        } catch (RuntimeException e) {
            return null;
        }
    }

    Invoice byId(long businessId, long id) {
        return jdbc.query("SELECT id, square_invoice_id, invoice_number, status, amount_cents, paid_cents, due_date, invoice_created_at, "
                        + "public_url, origin, last_error, reminded_3d_at, reminded_1d_at FROM deposit_invoice WHERE business_id = ? AND id = ?",
                rs -> {
                    if (!rs.next()) throw bad(HttpStatus.NOT_FOUND, "No such invoice");
                    return new Invoice(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getLong(6),
                            str(rs.getDate(7)), str(rs.getTimestamp(8)), rs.getString(9), rs.getString(10), rs.getString(11),
                            str(rs.getTimestamp(12)), str(rs.getTimestamp(13)));
                }, businessId, id);
    }

    void event(long businessId, long leadId, String text, String by) {
        jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'PAYMENT', ?, ?)", leadId, businessId, text, by);
    }

    static String cents(long cents) {
        return cents % 100 == 0 ? String.valueOf(cents / 100) : String.format("%.2f", cents / 100.0);
    }

    private static String message(Exception e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : (m.length() > 200 ? m.substring(0, 200) : m);
    }

    static ResponseStatusException bad(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
