package com.salonreview.marketing;

import com.salonreview.config.CurrentBusinessContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Live Stripe money per person (read only; test mode never counts). A payment can be known twice, as a charge in
 * {@code stripe_payment_seen} and as a paid row in {@code stripe_invoice}: it is counted once, from the charge when
 * there is one (it carries refunds), else from the invoice.
 */
@Service
public class StripeLeadMoney {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    /** How far apart an invoice's paid time and its charge may be when the charge does not name the invoice. */
    private static final Duration SAME_PAYMENT = Duration.ofDays(3);

    /** Net of refunds. */
    public record Paid(Instant at, BigDecimal amount) {}

    /**
     * What Stripe and the agreements say about one person.
     * {@code courseStart}/{@code tuition}: the next signed course that has not started; {@code lastCourseStart}: the latest one that has.
     */
    public static final class Person {
        final List<Paid> payments = new ArrayList<>();
        BigDecimal openInvoices = BigDecimal.ZERO;
        LocalDate courseStart, lastCourseStart;
        BigDecimal tuition = BigDecimal.ZERO;
        Boolean academyOverride;

        public boolean hasPayments() {
            return payments.stream().anyMatch(p -> p.amount().signum() > 0);
        }

        /** The owner's explicit "not Academy" wins over a Stripe payment. */
        public boolean paidAsStudent() {
            return hasPayments() && !Boolean.FALSE.equals(academyOverride);
        }
    }

    /**
     * Money of one person seen from a lead that came in at {@code since}. {@code collected}: paid from that day on, plus
     * a deposit paid earlier toward a signed course still ahead (the same rule Square uses for a booked procedure).
     * {@code prepaid}/{@code estimate}/{@code remaining} describe what is still ahead: the signed course, else open invoices.
     */
    public record View(BigDecimal collected, int payments, BigDecimal estimate, BigDecimal prepaid, BigDecimal remaining,
                       Instant nextAt) {
        static final View NONE = new View(BigDecimal.ZERO, 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null);

        public boolean ahead() {
            return remaining.signum() > 0 || prepaid.signum() > 0;
        }
    }

    /** Every person with Stripe money, an open invoice or a signed course, reachable by any of their lead row ids. */
    public static final class Book {
        private final Map<Long, Person> byRow;

        Book(Map<Long, Person> byRow) {
            this.byRow = byRow;
        }

        public Person of(long leadRowId) {
            return byRow.get(leadRowId);
        }
    }

    private final JdbcTemplate jdbc;
    private final CurrentBusinessContext business;

    public StripeLeadMoney(JdbcTemplate jdbc, CurrentBusinessContext business) {
        this.jdbc = jdbc;
        this.business = business;
    }

    public Book load() {
        long b = business.id();
        record Seen(long lead, String invoice, Instant at, long amount, long net) {}
        record Invoice(long lead, String id, String status, Instant paidAt, long cents) {}
        record Course(long lead, LocalDate start, BigDecimal tuition) {}
        List<Seen> seen = jdbc.query("SELECT lead_id, stripe_invoice_id, paid_at, amount_cents, amount_cents - refunded_cents "
                        + "FROM stripe_payment_seen WHERE business_id = ? AND livemode AND currency = 'usd' ORDER BY paid_at, stripe_id",
                (rs, i) -> new Seen(rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getLong(4), rs.getLong(5)), b);
        List<Invoice> invoices = jdbc.query("SELECT lead_id, stripe_invoice_id, status, paid_at, amount_cents FROM stripe_invoice "
                        + "WHERE business_id = ? AND livemode AND status IN ('PAID', 'OPEN') ORDER BY paid_at, id",
                (rs, i) -> new Invoice(rs.getLong(1), rs.getString(2), rs.getString(3), instant(rs.getTimestamp(4)), rs.getLong(5)), b);
        List<Course> courses = jdbc.query("SELECT lead_id, start_date, tuition FROM agreements WHERE business_id = ? AND status = 'SIGNED'",
                (rs, i) -> new Course(rs.getLong(1), rs.getDate(2).toLocalDate(), rs.getBigDecimal(3)), b);
        java.util.Set<Long> wanted = new java.util.HashSet<>();
        seen.forEach(x -> wanted.add(x.lead()));
        invoices.forEach(x -> wanted.add(x.lead()));
        courses.forEach(x -> wanted.add(x.lead()));
        if (wanted.isEmpty()) return new Book(Map.of());

        // All rows of a person share one Person, whichever row the payment or the lead list names.
        Map<String, Person> byKey = new HashMap<>();
        Map<Long, String> keyOfRow = new HashMap<>();
        jdbc.query("SELECT l.id, " + LeadFollowUpService.personKey("l") + " AS k, l.academy_override FROM lead_intake l "
                + "WHERE l.business_id = ? ORDER BY l.created_at, l.id", rs -> {
            String k = rs.getString("k");
            if (k == null) k = "id:" + rs.getLong("id");
            keyOfRow.put(rs.getLong("id"), k);
            Boolean override = (Boolean) rs.getObject("academy_override");
            Person p = byKey.computeIfAbsent(k, x -> new Person());
            if (override != null) p.academyOverride = override;
        }, b);
        java.util.function.LongFunction<Person> person = id -> byKey.get(keyOfRow.get(id));

        // Charges already matched to an invoice, so one charge never stands in for two invoices.
        boolean[] used = new boolean[seen.size()];
        for (Invoice inv : invoices) {
            if (!"PAID".equals(inv.status())) continue;
            for (int i = 0; i < seen.size(); i++) {
                if (inv.id() != null && inv.id().equals(seen.get(i).invoice())) used[i] = true;
            }
        }
        for (Seen s : seen) {
            Person p = person.apply(s.lead());
            if (p != null) p.payments.add(new Paid(s.at(), dollars(s.net())));
        }
        for (Invoice inv : invoices) {
            Person p = person.apply(inv.lead());
            if (p == null) continue;
            if ("OPEN".equals(inv.status())) {
                p.openInvoices = p.openInvoices.add(dollars(inv.cents()));
                continue;
            }
            if (inv.paidAt() == null || seen.stream().anyMatch(s -> inv.id() != null && inv.id().equals(s.invoice()))) continue;
            int match = -1;
            for (int i = 0; i < seen.size() && match < 0; i++) {
                Seen s = seen.get(i);
                if (!used[i] && s.invoice() == null && s.amount() == inv.cents() && person.apply(s.lead()) == p
                        && Duration.between(s.at(), inv.paidAt()).abs().compareTo(SAME_PAYMENT) <= 0) match = i;
            }
            if (match >= 0) used[match] = true;
            else p.payments.add(new Paid(inv.paidAt(), dollars(inv.cents())));
        }
        LocalDate today = LocalDate.now(LA);
        for (Course c : courses) {
            Person p = person.apply(c.lead());
            if (p == null) continue;
            if (c.start().isBefore(today)) {
                if (p.lastCourseStart == null || c.start().isAfter(p.lastCourseStart)) p.lastCourseStart = c.start();
            } else {
                if (p.courseStart == null || c.start().isBefore(p.courseStart)) p.courseStart = c.start();
                p.tuition = p.tuition.add(c.tuition());
            }
        }
        Map<Long, Person> byRow = new HashMap<>();
        keyOfRow.forEach((id, k) -> byRow.put(id, byKey.get(k)));
        return new Book(byRow);
    }

    static View view(Person p, Instant since, boolean withPrepaidBefore) {
        if (p == null) return View.NONE;
        BigDecimal fromSince = BigDecimal.ZERO, towardNext = BigDecimal.ZERO;
        int count = 0;
        Instant afterLast = p.lastCourseStart == null ? null : p.lastCourseStart.atStartOfDay(LA).toInstant();
        for (Paid x : p.payments) {
            if (!x.at().isBefore(since)) {
                fromSince = fromSince.add(x.amount());
                if (x.amount().signum() > 0) count++;
            }
            if (p.courseStart != null && (afterLast == null || x.at().isAfter(afterLast))) towardNext = towardNext.add(x.amount());
        }
        BigDecimal estimate, prepaid, remaining;
        Instant next = null;
        if (p.courseStart != null) {
            estimate = p.tuition;
            prepaid = towardNext.min(estimate);
            remaining = estimate.subtract(prepaid).max(BigDecimal.ZERO);
            next = p.courseStart.atStartOfDay(LA).toInstant();
        } else {
            estimate = p.openInvoices;
            prepaid = BigDecimal.ZERO;
            remaining = p.openInvoices;
        }
        BigDecimal before = withPrepaidBefore ? prepaid.subtract(fromSince).max(BigDecimal.ZERO) : BigDecimal.ZERO;
        if (before.signum() > 0) count++;
        return new View(fromSince.add(before), count, estimate, prepaid, remaining, next);
    }

    private static BigDecimal dollars(long cents) {
        return BigDecimal.valueOf(cents, 2);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
