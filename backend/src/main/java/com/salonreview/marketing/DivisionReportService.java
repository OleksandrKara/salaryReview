package com.salonreview.marketing;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.web.dto.GooglePpcDto;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The "By division" table of the Google PPC tab: spend by campaign, leads and money by lead, side by side with the
 * period of the same length just before. Costs and ROMI are worked out in the browser from these numbers (romi.ts).
 */
@Service
public class DivisionReportService {

    /** {@code procedures}: what materials are charged for (site-page deposit payers for Services, paying students otherwise). */
    public record Figures(BigDecimal spend, long clicks, int leads, int payers, BigDecimal collected, BigDecimal returningCollected,
                          int returningPayers, BigDecimal stripeRevenue, int stripePayments, BigDecimal left, int leftLeads,
                          int procedures, int campaignMismatch) {}

    public record Row(String key, String name, Figures current, Figures previous, DivisionService.Assumptions assumptions) {}

    public record Campaign(long campaignId, String name, String division, boolean auto, BigDecimal spend) {}

    /** Live Stripe payments no lead could be found for. Nobody is credited with them. */
    public record Unmatched(int count, BigDecimal amount, int allCount, BigDecimal allAmount) {}

    public record Report(List<Row> divisions, List<Campaign> campaigns, Unmatched unmatched, String previousFrom, String previousTo) {}

    private final DivisionService divisions;
    private final AdLeadsService ads;
    private final MarketingConversionsService conversions;
    private final JdbcTemplate jdbc;
    private final CurrentBusinessContext business;

    public DivisionReportService(DivisionService divisions, AdLeadsService ads, MarketingConversionsService conversions,
                                 JdbcTemplate jdbc, CurrentBusinessContext business) {
        this.divisions = divisions;
        this.ads = ads;
        this.conversions = conversions;
        this.jdbc = jdbc;
        this.business = business;
    }

    /** The slice of the page for one division; null or ALL (or a business with one division) means everything. */
    public MarketingConversionsService.Scope scope(String division) {
        if (division == null) return null;
        List<DivisionService.Division> list = divisions.list();
        var assignments = divisions.assignments();
        Map<String, String> customers = ads.divisionOfGoogleCustomers();
        String fallback = DivisionService.fallback(list);
        boolean academy = DivisionService.ACADEMY.equals(division);
        boolean hasAcademy = list.stream().anyMatch(d -> DivisionService.ACADEMY.equals(d.key()));
        return new MarketingConversionsService.Scope(
                id -> assignments.containsKey(id) && division.equals(assignments.get(id).division()),
                customer -> division.equals(customers.getOrDefault(customer, fallback)),
                slug -> AdLeadsService.PAGE_ACADEMY.equals(slug) && hasAcademy ? academy : division.equals(fallback),
                academy);
    }

    /** The requested division, or null for "everything": a blank or ALL value, or a business that has only one. */
    public String normalize(String division) {
        if (division == null || division.isBlank() || "ALL".equalsIgnoreCase(division)) return null;
        if (divisions.list().size() < 2) return null;
        return divisions.require(division.toUpperCase(java.util.Locale.ROOT)).key();
    }

    public Report report(LocalDate from, LocalDate to) {
        return report(from, to, true);
    }

    /** {@code compare} false leaves out the period before (the page asks for it separately, after the first paint). */
    public Report report(LocalDate from, LocalDate to, boolean compare) {
        List<DivisionService.Division> list = divisions.list();
        if (list.size() < 2) {
            return new Report(list.stream().map(d -> new Row(d.key(), d.name(), null, null, null)).toList(), List.of(), null, null, null);
        }
        LocalDate previousFrom = null, previousTo = null;
        if (compare && from != null && to != null && !to.isBefore(from)) {
            previousTo = from.minusDays(1);
            previousFrom = previousTo.minusDays(ChronoUnit.DAYS.between(from, to));
        }
        Map<String, Figures> current = figures(list, from, to);
        Map<String, Figures> previous = previousFrom == null ? Map.of() : figures(list, previousFrom, previousTo);
        var assumptions = divisions.assumptions();
        List<Row> rows = list.stream().map(d -> new Row(d.key(), d.name(), current.get(d.key()), previous.get(d.key()),
                assumptions.get(d.key()))).toList();
        var assignments = divisions.assignments();
        var spent = campaignMicros(from, to);
        List<Campaign> campaigns = assignments.values().stream()
                .map(a -> new Campaign(a.campaignId(), a.name(), a.division(), a.auto(),
                        BigDecimal.valueOf(spent.getOrDefault(a.campaignId(), new long[2])[0], 6).setScale(2, RoundingMode.HALF_UP)))
                .sorted((x, y) -> y.spend().compareTo(x.spend()))
                .toList();
        return new Report(rows, campaigns, unmatched(from, to),
                previousFrom == null ? null : previousFrom.toString(), previousTo == null ? null : previousTo.toString());
    }

    // The figures take many queries (every lead of the period is looked at) and move slowly: kept for a minute.
    private final TtlCache<String, Map<String, Figures>> figuresCache = new TtlCache<>(60_000);

    private Map<String, Figures> figures(List<DivisionService.Division> list, LocalDate from, LocalDate to) {
        String key = business.id() + "|" + from + "|" + to + "|" + DivisionService.version();
        return figuresCache.get(key, () -> computeFigures(list, from, to));
    }

    private Map<String, Figures> computeFigures(List<DivisionService.Division> list, LocalDate from, LocalDate to) {
        var money = ads.byDivision(from, to);
        var assignments = divisions.assignments();
        var spent = campaignMicros(from, to);
        long[] micros = new long[list.size()];
        long[] clicks = new long[list.size()];
        spent.forEach((id, v) -> {
            var a = assignments.get(id);
            for (int i = 0; i < list.size(); i++) {
                if (a != null && list.get(i).key().equals(a.division())) {
                    micros[i] += v[0];
                    clicks[i] += v[1];
                }
            }
        });
        BigDecimal[] spend = toCents(micros);
        String fallback = DivisionService.fallback(list);
        Map<String, Figures> out = new java.util.HashMap<>();
        for (int i = 0; i < list.size(); i++) {
            String key = list.get(i).key();
            var m = money.get(key);
            int procedures = m.payers() + m.returningPayers();
            if (key.equals(fallback)) {
                GooglePpcDto dto = conversions.googlePpc(from, to, scope(key));
                procedures = (int) dto.results().deposits();
            }
            out.put(key, new Figures(spend[i], clicks[i], m.leads(), m.payers(), m.collected(), m.returningCollected(),
                    m.returningPayers(), m.stripeCollected(), m.stripePayments(), m.left(), m.leftLeads(), procedures,
                    m.campaignMismatch()));
        }
        return out;
    }

    /** Micros to cents so that the parts add up to the rounded total (largest remainder). */
    static BigDecimal[] toCents(long[] micros) {
        long total = 0, floors = 0;
        long[] cents = new long[micros.length];
        for (int i = 0; i < micros.length; i++) {
            total += micros[i];
            cents[i] = micros[i] / 10_000;
            floors += cents[i];
        }
        long missing = (total + 5_000) / 10_000 - floors;
        boolean[] bumped = new boolean[micros.length];
        for (; missing > 0; missing--) {
            int best = -1;
            for (int i = 0; i < micros.length; i++) {
                if (!bumped[i] && (best < 0 || micros[i] % 10_000 > micros[best] % 10_000)) best = i;
            }
            bumped[best] = true;
            cents[best]++;
        }
        BigDecimal[] out = new BigDecimal[micros.length];
        for (int i = 0; i < micros.length; i++) out[i] = BigDecimal.valueOf(cents[i], 2);
        return out;
    }

    /** {cost in micros, clicks} per campaign for the window, the same rows the campaign table shows. */
    private Map<Long, long[]> campaignMicros(LocalDate from, LocalDate to) {
        Map<Long, long[]> out = new java.util.HashMap<>();
        java.sql.Date f = from == null ? null : java.sql.Date.valueOf(from);
        java.sql.Date t = to == null ? null : java.sql.Date.valueOf(to);
        jdbc.query("SELECT campaign_id, SUM(cost_micros), SUM(clicks) FROM google_ads_daily WHERE business_id = ? "
                        + "AND (?::date IS NULL OR day >= ?) AND (?::date IS NULL OR day <= ?) GROUP BY campaign_id",
                rs -> { out.put(rs.getLong(1), new long[]{rs.getLong(2), rs.getLong(3)}); }, business.id(), f, f, t, t);
        return out;
    }

    private Unmatched unmatched(LocalDate from, LocalDate to) {
        java.sql.Date f = from == null ? null : java.sql.Date.valueOf(from);
        java.sql.Date t = to == null ? null : java.sql.Date.valueOf(to);
        String inPeriod = "(?::date IS NULL OR (paid_at AT TIME ZONE 'America/Los_Angeles')::date >= ?) "
                + "AND (?::date IS NULL OR (paid_at AT TIME ZONE 'America/Los_Angeles')::date <= ?)";
        List<Unmatched> out = new ArrayList<>();
        jdbc.query("SELECT count(*) FILTER (WHERE " + inPeriod + "), "
                        + "COALESCE(sum(amount_cents - refunded_cents) FILTER (WHERE " + inPeriod + "), 0), count(*), "
                        + "COALESCE(sum(amount_cents - refunded_cents), 0) FROM stripe_unmatched_payment "
                        + "WHERE business_id = ? AND livemode AND currency = 'usd' AND amount_cents > refunded_cents",
                rs -> {
                    out.add(new Unmatched(rs.getInt(1), BigDecimal.valueOf(rs.getLong(2), 2), rs.getInt(3), BigDecimal.valueOf(rs.getLong(4), 2)));
                }, f, f, t, t, f, f, t, t, business.id());
        return out.get(0);
    }
}
