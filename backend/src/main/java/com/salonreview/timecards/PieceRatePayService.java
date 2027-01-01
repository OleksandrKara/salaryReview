package com.salonreview.timecards;

import com.salonreview.square.SettlementPreviewService;
import com.salonreview.square.SquareMonthAggregator.AttributedService;
import com.salonreview.timecards.PieceRateEngine.Day;
import com.salonreview.timecards.PieceRateEngine.Result;
import com.salonreview.timecards.PieceRateEngine.Terms;
import com.salonreview.timecards.TimecardBlocks.Block;
import com.salonreview.timecards.TimecardDayService.DayCalc;
import com.salonreview.timecards.TimecardTypes.TimeSpan;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Pay for W2 employees paid a percentage of revenue, for one half-month: gathers each day's hours from the time cards
 * and revenue from the settlement data, runs {@link PieceRateEngine}, then adds the premiums for missed meals and rests
 * (one hour at the week's regular rate each). It is a separate view from the hourly payroll summary: nothing here feeds
 * or changes that one.
 */
@Service
public class PieceRatePayService {

    /** What is known about one calendar day of one person; the loader fills it, {@link #compute} only does sums. */
    public record DayFacts(LocalDate date, long workedMinutes, long productiveMinutes, long restMinutes, long revenueCents,
                           boolean approved, boolean mealPremium, boolean restPremium, int openFindings) {}

    public record ProviderPay(Long providerId, String name, String from, String to, boolean hasTerms, int percentBasisPoints,
                              String revenueBasis, Result engine, int mealPremiumCents, int restPremiumCents,
                              int wagesCents, long tipsCents, long totalCents, int unapprovedDays, int openFindings,
                              int adjustmentsCount, List<String> warnings) {}

    public record Summary(String from, String to, boolean complete, List<ProviderPay> providers) {}

    private final JdbcTemplate jdbc;
    private final TimecardDayService days;
    private final SettlementPreviewService previews;
    private final PayTermsService terms;
    private final PieceRateEngine engine = new PieceRateEngine(new CaWagePolicy(TimecardDayService.RULES));

    public PieceRatePayService(JdbcTemplate jdbc, TimecardDayService days, SettlementPreviewService previews,
                               PayTermsService terms) {
        this.jdbc = jdbc;
        this.days = days;
        this.previews = previews;
        this.terms = terms;
    }

    public Summary summary(Long businessId, int year, int month, int half) {
        LocalDate[] p = PayPeriodSummaryService.period(year, month, half);
        List<Long> ids = jdbc.queryForList("SELECT id FROM providers WHERE business_id = ? AND worker_type = 'W2_COMMISSION' AND active "
                + "ORDER BY display_name", Long.class, businessId);
        List<ProviderPay> out = new ArrayList<>();
        for (Long id : ids) out.add(forProvider(businessId, id, p[0], p[1], year, month, half));
        boolean complete = out.stream().allMatch(x -> x.hasTerms() && x.unapprovedDays() == 0);
        return new Summary(p[0].toString(), p[1].toString(), complete, out);
    }

    ProviderPay forProvider(Long businessId, Long providerId, LocalDate from, LocalDate to, int year, int month, int half) {
        String name = jdbc.queryForObject("SELECT display_name FROM providers WHERE id = ?", String.class, providerId);
        var stored = terms.on(businessId, providerId, to);
        List<String> warnings = new ArrayList<>();
        if (stored.isEmpty()) {
            warnings.add("No pay terms are set for this period.");
            return new ProviderPay(providerId, name, from.toString(), to.toString(), false, 0, null, null, 0, 0, 0, 0, 0, 0, 0, 0, warnings);
        }
        if (terms.on(businessId, providerId, from).map(s -> !s.terms().percent().equals(stored.get().terms().percent())).orElse(true)) {
            warnings.add("The pay terms changed inside this period: the terms in force at the end are used for all of it.");
        }
        LocalDate weekFrom = from.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate weekTo = to.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
        boolean net = "NET".equals(stored.get().revenueBasis());
        Map<LocalDate, Long> revenue = new HashMap<>();
        Map<LocalDate, Long> tips = new HashMap<>();
        for (YearMonth ym = YearMonth.from(weekFrom); !ym.isAfter(YearMonth.from(weekTo)); ym = ym.plusMonths(1)) {
            var detail = previews.providerDetail(ym.getYear(), ym.getMonthValue(), providerId);
            for (AttributedService s : detail.services()) {
                LocalDate d = LocalDate.parse(s.date());
                revenue.merge(d, cents(net ? s.net() : s.gross()), Long::sum);
                tips.merge(d, cents(s.tip()), Long::sum);
            }
        }
        var payout = previews.previewForProvider(year, month, providerId);
        int counted = payout == null ? 0 : (half == 1 ? payout.firstHalf() : payout.secondHalf()) == null ? 0
                : (half == 1 ? payout.firstHalf() : payout.secondHalf()).countedServices();
        int adjustments = 0;
        if (payout != null) {
            var hs = half == 1 ? payout.firstHalf() : payout.secondHalf();
            if (hs != null && hs.adjustments() != null && hs.adjustments().signum() != 0) adjustments = 1;
        }
        if (adjustments > 0) warnings.add("This period has refunds or manual adjustments entered. They are not part of this calculation: review them by hand.");

        List<DayFacts> facts = new ArrayList<>();
        for (LocalDate d = weekFrom; !d.isAfter(weekTo); d = d.plusDays(1)) {
            DayCalc c = days.calc(businessId, providerId, d);
            var a = c.analysis();
            long rest = a == null ? 0 : (long) Math.min(a.restsEvidenced(), a.restsRequired()) * TimecardDayService.RULES.restMinutes();
            int open = 0;
            if (a != null) for (var f : a.findings()) if (f.code().severity() != TimecardTypes.Severity.INFO) open++;
            facts.add(new DayFacts(d, c.paidMinutes(), productiveMinutes(c.blocks()), rest, revenue.getOrDefault(d, 0L),
                    "APPROVED".equals(c.status()), a != null && a.mealPremium(), a != null && a.restPremium(), open));
        }
        long tipsCents = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) tipsCents += tips.getOrDefault(d, 0L);
        return compute(providerId, name, from, to, facts, counted, stored.get().terms(), stored.get().revenueBasis(), tipsCents,
                adjustments, warnings);
    }

    /** The pure part: facts in, pay out. {@code facts} covers whole Monday to Sunday weeks around the period. */
    ProviderPay compute(Long providerId, String name, LocalDate from, LocalDate to, List<DayFacts> facts, int counted,
                        Terms t, String basis, long tipsCents, int adjustments, List<String> warnings) {
        List<List<Day>> weeks = new ArrayList<>();
        for (int i = 0; i < facts.size(); i += 7) {
            List<Day> w = new ArrayList<>();
            for (DayFacts f : facts.subList(i, i + 7)) {
                boolean in = !f.date().isBefore(from) && !f.date().isAfter(to);
                w.add(new Day(f.date(), in, f.workedMinutes(), f.productiveMinutes(), f.restMinutes(), f.revenueCents()));
            }
            weeks.add(w);
        }
        Result r = engine.compute(weeks, counted, t);
        Map<LocalDate, Integer> rate = new HashMap<>();
        r.days().forEach(d -> rate.put(d.date(), d.regularRateCents()));
        int meal = 0, rest = 0, unapproved = 0, open = 0;
        for (DayFacts f : facts) {
            if (f.date().isBefore(from) || f.date().isAfter(to) || f.workedMinutes() == 0) continue;
            int hour = rate.getOrDefault(f.date(), 0);
            if (f.mealPremium()) meal += hour;
            if (f.restPremium()) rest += hour;
            if (!f.approved()) unapproved++;
            open += f.openFindings();
        }
        int wages = r.totalCents() + meal + rest;
        return new ProviderPay(providerId, name, from.toString(), to.toString(), true,
                t.percent().movePointRight(4).intValue(), basis, r, meal, rest, wages, tipsCents, wages + tipsCents,
                unapproved, open, adjustments, warnings);
    }

    /** Minutes spent on appointments: the union of the appointment blocks, not the hand-added ones. */
    static long productiveMinutes(List<Block> blocks) {
        List<TimeSpan> spans = new ArrayList<>();
        for (Block b : blocks) if (TimecardBlocks.APPOINTMENT.equals(b.kind())) spans.add(new TimeSpan(b.start(), b.end()));
        spans.sort(Comparator.comparing(TimeSpan::start));
        long total = 0;
        Instant curEnd = null;
        Instant curStart = null;
        for (TimeSpan s : spans) {
            if (curEnd == null || s.start().isAfter(curEnd)) {
                if (curEnd != null) total += new TimeSpan(curStart, curEnd).minutes();
                curStart = s.start();
                curEnd = s.end();
            } else if (s.end().isAfter(curEnd)) {
                curEnd = s.end();
            }
        }
        if (curEnd != null) total += new TimeSpan(curStart, curEnd).minutes();
        return total;
    }

    private static long cents(BigDecimal d) {
        return d == null ? 0 : d.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValue();
    }

    /** Summary rows first, a blank line, then one row per day. Tips are separate and always in full. */
    public String csv(Summary s) {
        StringBuilder sb = new StringBuilder();
        sb.append("Period,Provider,Worked hours,Service revenue,Percent,Percentage pay,Downtime pay,Rest pay,Overtime premium,")
                .append("Volume bonus,Minimum wage top-up,Guarantee top-up,Meal premium,Rest premium,Gross wages,Tips,Total to pay,")
                .append("Unapproved days,Open findings\n");
        String period = s.from() + " to " + s.to();
        for (ProviderPay p : s.providers()) {
            if (!p.hasTerms()) {
                sb.append(period).append(',').append(q(p.name())).append(",no pay terms\n");
                continue;
            }
            Result r = p.engine();
            sb.append(period).append(',').append(q(p.name())).append(',').append(hours(r.workedMinutes())).append(',')
                    .append(money(r.revenueCents())).append(',').append(String.format(Locale.US, "%.2f%%", p.percentBasisPoints() / 100.0)).append(',')
                    .append(money(r.pieceCents())).append(',').append(money(r.downtimeCents())).append(',').append(money(r.restCents())).append(',')
                    .append(money(r.overtimeCents())).append(',').append(money(r.bonusCents())).append(',').append(money(r.minimumTopUpCents())).append(',')
                    .append(money(r.guaranteeTopUpCents())).append(',').append(money(p.mealPremiumCents())).append(',').append(money(p.restPremiumCents())).append(',')
                    .append(money(p.wagesCents())).append(',').append(money(p.tipsCents())).append(',').append(money(p.totalCents())).append(',')
                    .append(p.unapprovedDays()).append(',').append(p.openFindings()).append('\n');
        }
        sb.append('\n').append("Provider,Date,Worked hours,Service revenue,Percentage pay,Downtime pay,Rest pay,Overtime premium,Day total\n");
        for (ProviderPay p : s.providers()) {
            if (!p.hasTerms()) continue;
            for (var d : p.engine().days()) {
                if (d.workedMinutes() == 0 && d.revenueCents() == 0) continue;
                sb.append(q(p.name())).append(',').append(d.date()).append(',').append(hours(d.workedMinutes())).append(',')
                        .append(money(d.revenueCents())).append(',').append(money(d.pieceCents())).append(',').append(money(d.downtimeCents())).append(',')
                        .append(money(d.restCents())).append(',').append(money(d.overtimeCents())).append(',').append(money(d.totalCents())).append('\n');
            }
        }
        return sb.toString();
    }

    private static String q(String s) {
        if (s == null) return "";
        return s.contains(",") || s.contains("\"") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }

    private static String hours(long minutes) {
        return String.format(Locale.US, "%.2f", minutes / 60.0);
    }

    private static String money(long cents) {
        return String.format(Locale.US, "%.2f", cents / 100.0);
    }
}
