package com.salonreview.marketing;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** Google PPC split by division with Stripe money; runs on a real Postgres and rolls back. */
@SpringBootTest
@Transactional
class DivisionReportTest {

    private static final LocalDate FROM = LocalDate.of(2026, 11, 1);
    private static final LocalDate TO = LocalDate.of(2026, 11, 30);

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CurrentBusinessContext context;
    @Autowired private AdLeadsService ads;
    @Autowired private DivisionService divisions;
    @Autowired private DivisionReportService report;
    @Autowired private MarketingConversionsService conversions;

    private long business(boolean academy) {
        long b = businesses.save(Business.builder().name("Div").shortCode("dv-" + System.nanoTime()).timezone("America/Los_Angeles").active(true).build()).getId();
        jdbc.update("INSERT INTO business_division (business_id, key, name, sort_order) VALUES (?, 'SERVICES', 'Services', 0)", b);
        if (academy) jdbc.update("INSERT INTO business_division (business_id, key, name, sort_order) VALUES (?, 'ACADEMY', 'Academy', 1)", b);
        return b;
    }

    private void spend(long b, long campaign, String name, long micros) {
        jdbc.update("INSERT INTO google_ads_daily (customer_id, business_id, campaign_id, day, campaign_name, cost_micros, clicks) "
                + "VALUES ('c', ?, ?, '2026-11-10', ?, ?, 10)", b, campaign, name, micros);
    }

    private long lead(long b, String phone, String channel, String customer, String created) {
        return jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, phone_number, square_customer_id, outcome, status, created_at) "
                + "VALUES (?, ?, 'Google Ads', ?, ?, 'CREATED', 'NEW', ?::timestamptz) RETURNING id", Long.class, b, channel, phone, customer, created);
    }

    private void square(long b, String customer, String amount, String at) {
        jdbc.update("INSERT INTO square_payment (business_id, square_payment_id, square_customer_id, status, total_money, tip_money, created_at) "
                + "VALUES (?, ?, ?, 'COMPLETED', ?::numeric, 0, ?::timestamptz)", b, "P" + System.nanoTime(), customer, amount, at);
    }

    private void charge(long b, long lead, long cents, long refunded, boolean live, String invoice, String at) {
        jdbc.update("INSERT INTO stripe_payment_seen (business_id, stripe_id, lead_id, livemode, amount_cents, refunded_cents, currency, paid_at, stripe_invoice_id) "
                + "VALUES (?, ?, ?, ?, ?, ?, 'usd', ?::timestamptz, ?)", b, "ch_" + System.nanoTime(), lead, live, cents, refunded, at, invoice);
    }

    private void invoice(long b, long lead, String id, long cents, String status, boolean live, String paidAt) {
        jdbc.update("INSERT INTO stripe_invoice (business_id, lead_id, stripe_invoice_id, request_id, livemode, kind, status, student_name, "
                + "student_email, course_name, amount_cents, payment_methods, due_date, paid_at) "
                + "VALUES (?, ?, ?, ?, ?, 'CUSTOM', ?, 's', 's@x.co', 'c', ?, 'card', '2026-12-01', ?::timestamptz)",
                b, lead, id, "r" + System.nanoTime(), live, status, cents, paidAt);
    }

    @Test
    void oneDivisionKeepsEverythingTogether() {
        long b = business(false);
        spend(b, 1, "Search Academy course", 100_000_000);
        lead(b, "+16195550101", "Academy", "A1", "2026-11-05T18:00:00Z");
        square(b, "A1", "120", "2026-11-06T18:00:00Z");
        context.runAs(b, () -> {
            assertThat(report.normalize("ACADEMY")).isNull();
            assertThat(report.report(FROM, TO).campaigns()).isEmpty();
            assertThat(ads.money(FROM, TO).collected()).isEqualByComparingTo("120");
            assertThat(divisions.assignments().get(1L).division()).isEqualTo("SERVICES");
        });
    }

    @Test
    void divisionsAddUpToTheWholeAndStripeCountsOnce() {
        long b = business(true);
        spend(b, 1, "Inweb / Search / Eyebrow", 33_335_000);
        spend(b, 2, "Inweb / Search / Academy", 33_335_000);
        spend(b, 3, "Inweb / Search / Basic", 33_335_000);
        lead(b, "+16195550201", "Form", "S1", "2026-11-05T18:00:00Z");
        square(b, "S1", "450", "2026-11-06T18:00:00Z");
        long student = lead(b, "+16195550202", "Academy", null, "2026-11-07T18:00:00Z");
        // Charge that names its invoice, and the same invoice: once.
        charge(b, student, 100_000, 0, true, "in_linked", "2026-11-08T18:00:00Z");
        invoice(b, student, "in_linked", 100_000, "PAID", true, "2026-11-08T18:00:05Z");
        // Charge that does not name its invoice (recorded before the column existed): once, minus the refund.
        charge(b, student, 50_000, 10_000, true, null, "2026-11-09T18:00:00Z");
        invoice(b, student, "in_old", 50_000, "PAID", true, "2026-11-09T19:00:00Z");
        // Paid invoice without a charge row counts; test mode never does; an open invoice is still to collect.
        invoice(b, student, "in_only", 20_000, "PAID", true, "2026-11-10T18:00:00Z");
        invoice(b, student, "in_test", 999_900, "PAID", false, "2026-11-10T18:00:00Z");
        charge(b, student, 777_700, 0, false, null, "2026-11-10T18:00:00Z");
        invoice(b, student, "in_open", 150_000, "OPEN", true, null);
        // Not tagged Academy but paid through Stripe: a student.
        long untagged = lead(b, "+16195550203", "SMS", null, "2026-11-11T18:00:00Z");
        charge(b, untagged, 30_000, 0, true, null, "2026-11-12T18:00:00Z");
        jdbc.update("INSERT INTO stripe_unmatched_payment (business_id, stripe_id, livemode, reason, amount_cents, currency, paid_at) "
                + "VALUES (?, 'u1', TRUE, 'NO_MATCH', 40000, 'usd', '2026-11-12T18:00:00Z')", b);

        context.runAs(b, () -> {
            var all = ads.money(FROM, TO);
            var services = ads.money(FROM, TO, "SERVICES");
            var academy = ads.money(FROM, TO, "ACADEMY");
            assertThat(services.collected()).isEqualByComparingTo("450");
            assertThat(academy.collected()).isEqualByComparingTo("1900"); // 1000 + 400 + 200 + 300
            assertThat(all.collected()).isEqualByComparingTo(services.collected().add(academy.collected()));
            assertThat(all.payers()).isEqualTo(services.payers() + academy.payers()).isEqualTo(3);
            assertThat(academy.periodLeft()).isEqualByComparingTo("1500");
            assertThat(all.periodLeft()).isEqualByComparingTo(services.periodLeft().add(academy.periodLeft()));
            assertThat(ads.googleLeads(FROM, TO, "ACADEMY")).hasSize(2);
            assertThat(ads.googleLeads(FROM, TO)).hasSize(3);
            assertThat(ads.cohort("Google Ads", FROM, TO).collected()).isEqualByComparingTo(all.collected());

            var r = report.report(FROM, TO);
            var s = r.divisions().get(0).current();
            var a = r.divisions().get(1).current();
            BigDecimal total = conversions.googlePpc(FROM, TO).spend();
            assertThat(total).isEqualByComparingTo("100.01");
            assertThat(s.spend().add(a.spend())).isEqualByComparingTo(total);
            assertThat(s.leads() + a.leads()).isEqualTo(3);
            assertThat(a.collected()).isEqualByComparingTo(academy.collected());
            assertThat(a.stripeRevenue()).isEqualByComparingTo("1900");
            assertThat(r.unmatched().count()).isEqualTo(1);
            assertThat(r.unmatched().amount()).isEqualByComparingTo("400");
            assertThat(r.previousFrom()).isEqualTo("2026-10-02");
            assertThat(r.previousTo()).isEqualTo("2026-10-31");
            assertThat(report.report(null, null).previousFrom()).isNull();

            assertThat(conversions.googlePpc(FROM, TO, report.scope("ACADEMY")).campaigns()).extracting("campaignId").containsExactlyInAnyOrder(2L, 3L);
            divisions.assign(3, "SERVICES", "owner");
            assertThat(conversions.googlePpc(FROM, TO, report.scope("ACADEMY")).campaigns()).extracting("campaignId").containsExactly(2L);
            assertThat(divisions.assignments().get(3L).auto()).isFalse();
            divisions.assign(3, null, "owner");
            assertThat(divisions.assignments().get(3L).division()).isEqualTo("ACADEMY");
        });
    }

    @Test
    void depositPaidBeforeTheLeadCountsForASignedCourseStillAhead() {
        long b = business(true);
        long student = lead(b, "+16195550301", "Academy", null, "2026-11-20T18:00:00Z");
        charge(b, student, 100_000, 0, true, null, "2026-11-01T18:00:00Z");
        context.runAs(b, () -> assertThat(ads.money(FROM, TO).collected()).isEqualByComparingTo("0"));
        jdbc.update("INSERT INTO agreements (business_id, lead_id, status, student_name, student_email, certificate_name, course_name, "
                + "start_date, tuition, balance_due_date, webhook_token) VALUES (?, ?, 'SIGNED', 's', 's@x.co', 's', 'c', ?, 3000, ?, ?)",
                b, student, java.sql.Date.valueOf(LocalDate.now().plusDays(30)), java.sql.Date.valueOf(LocalDate.now().plusDays(16)),
                "t" + System.nanoTime());
        context.runAs(b, () -> {
            var m = ads.money(FROM, TO);
            assertThat(m.collected()).isEqualByComparingTo("1000");
            assertThat(m.periodLeft()).isEqualByComparingTo("2000");
        });
    }

    @Test
    void centsOfTheDivisionsAddUpToTheRoundedTotal() {
        BigDecimal[] parts = DivisionReportService.toCents(new long[]{33_335_000, 33_335_000, 33_335_000});
        assertThat(parts[0].add(parts[1]).add(parts[2])).isEqualByComparingTo("100.01");
    }

    @Test
    void campaignNamesPickADefaultDivision() {
        var both = java.util.List.of(new DivisionService.Division("SERVICES", "Services"), new DivisionService.Division("ACADEMY", "Academy"));
        for (String name : new String[]{"Inweb / Search / Academy / макс конв", "PMU_course_SD", "Basic training", "Курсы бровей"}) {
            assertThat(DivisionService.guess(name, both)).as(name).isEqualTo("ACADEMY");
        }
        assertThat(DivisionService.guess("Inweb / PMax / Permanent / Powder", both)).isEqualTo("SERVICES");
    }
}
