package com.salonreview.timecards;

import com.salonreview.timecards.TimecardTypes.DayPay;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Pay for a W2 employee paid a percentage of service revenue (California piece rate, Labor Code 226.2), one half-month
 * at a time. Pure: hours and revenue in, a breakdown in cents out. The pieces are paid separately, as the law requires:
 * <ol>
 *   <li>the percentage of revenue for the work itself;</li>
 *   <li>downtime (setup, cleanup, waiting at work) at a fixed hourly rate;</li>
 *   <li>paid rest breaks at the week's average hourly pay (percentage plus downtime, divided by the hours worked other
 *       than rests);</li>
 *   <li>the overtime premium, 0.5 (1.0 after twelve hours) times the week's regular rate, because the straight time of
 *       every hour is already paid by the three items above;</li>
 *   <li>the volume bonus per service over a threshold, which is part of the regular rate;</li>
 *   <li>a top-up where the percentage for the work falls short of the minimum wage for those hours;</li>
 *   <li>an optional guarantee: the total never falls below a share of the period's revenue.</li>
 * </ol>
 * Tips are not part of this and are paid in full elsewhere. Weeks run Monday to Sunday and may start or end outside the
 * period: days outside count toward the week's overtime but earn nothing in this period.
 */
public final class PieceRateEngine {

    /** What the employee is paid, set per person. {@code guaranteePercent} is null when there is no guarantee. */
    public record Terms(BigDecimal percent, int downtimeRateCents, int bonusThreshold, int bonusCents,
                        int minimumWageCents, BigDecimal guaranteePercent) {}

    /** One calendar day. {@code workedMinutes} is paid time (the timecard minus unpaid breaks), {@code restMinutes} the
     * paid rest taken inside it, {@code productiveMinutes} the time spent on the appointments themselves. */
    public record Day(LocalDate date, boolean inPeriod, long workedMinutes, long productiveMinutes, long restMinutes,
                      long revenueCents) {}

    public record DayLine(LocalDate date, long workedMinutes, long revenueCents, int pieceCents, int downtimeCents,
                          int restCents, int overtimeCents, int totalCents, int regularRateCents) {}

    public record Result(int pieceCents, int downtimeCents, int restCents, int overtimeCents, int bonusCents,
                         int minimumTopUpCents, int guaranteeTopUpCents, int totalCents, long revenueCents,
                         long workedMinutes, List<DayLine> days) {}

    private final CaWagePolicy policy;

    public PieceRateEngine(CaWagePolicy policy) {
        this.policy = policy;
    }

    /** @param weeks whole workweeks, seven days each, oldest first
     *  @param countedServices full services counted for the volume bonus in the period */
    public Result compute(List<List<Day>> weeks, int countedServices, Terms terms) {
        int bonus = Math.max(0, countedServices - terms.bonusThreshold()) * terms.bonusCents();
        long periodMinutes = 0;
        for (List<Day> week : weeks) {
            for (Day d : week) if (d.inPeriod()) periodMinutes += d.workedMinutes();
        }
        int piece = 0, downtime = 0, rest = 0, overtime = 0, topUp = 0;
        long revenue = 0;
        List<DayLine> lines = new ArrayList<>();
        for (List<Day> week : weeks) {
            if (week.size() != 7) throw new IllegalArgumentException("a workweek has seven days");
            List<LocalDate> dates = week.stream().map(Day::date).toList();
            List<Long> worked = week.stream().map(Day::workedMinutes).toList();
            List<DayPay> pays = policy.weekPay(dates, worked);

            double weekHours = 0, restHours = 0, productiveHours = 0;
            long weekPieceC = 0, weekDownC = 0;
            double[] dayPieceC = new double[7], dayDownC = new double[7];
            for (int i = 0; i < 7; i++) {
                Day d = week.get(i);
                double workedH = d.workedMinutes() / 60.0;
                double prodH = Math.min(d.productiveMinutes(), Math.max(0, d.workedMinutes() - d.restMinutes())) / 60.0;
                double restH = Math.min(d.restMinutes(), d.workedMinutes()) / 60.0;
                double downH = Math.max(0, workedH - prodH - restH);
                dayPieceC[i] = terms.percent().doubleValue() * d.revenueCents();
                dayDownC[i] = downH * terms.downtimeRateCents();
                weekHours += workedH;
                restHours += restH;
                productiveHours += prodH;
                weekPieceC += Math.round(dayPieceC[i]);
                weekDownC += Math.round(dayDownC[i]);
            }
            // The week's average pay per hour that is not a rest, and its regular rate over all hours.
            double nonRestHours = weekHours - restHours;
            double avgCents = nonRestHours > 0 ? (weekPieceC + weekDownC) / nonRestHours : 0;
            double restC = avgCents * restHours;
            // Bonus share of the week, spread by worked time, so the regular rate sees it.
            double weekShare = periodMinutes == 0 ? 0 : (double) week.stream().filter(Day::inPeriod).mapToLong(Day::workedMinutes).sum() / periodMinutes;
            double weekBonusC = bonus * weekShare;
            double regularRate = weekHours > 0 ? (weekPieceC + weekDownC + restC + weekBonusC) / weekHours : 0;

            double weekMinWageShortC = Math.max(0, productiveHours * terms.minimumWageCents() - weekPieceC);
            for (int i = 0; i < 7; i++) {
                Day d = week.get(i);
                DayPay p = pays.get(i);
                double workedH = d.workedMinutes() / 60.0;
                double restH = Math.min(d.restMinutes(), d.workedMinutes()) / 60.0;
                double premiumHours = 0.5 * p.overtimeMinutes() / 60.0 + 1.0 * p.doubleTimeMinutes() / 60.0;
                double otC = regularRate * premiumHours;
                double dayRestC = avgCents * restH;
                if (!d.inPeriod()) continue;
                int pc = (int) Math.round(dayPieceC[i]);
                int dc = (int) Math.round(dayDownC[i]);
                int rc = (int) Math.round(dayRestC);
                int oc = (int) Math.round(otC);
                piece += pc; downtime += dc; rest += rc; overtime += oc;
                revenue += d.revenueCents();
                lines.add(new DayLine(d.date(), d.workedMinutes(), d.revenueCents(), pc, dc, rc, oc, pc + dc + rc + oc,
                        (int) Math.round(regularRate)));
            }
            // The minimum wage top-up belongs to the days of the week that are in this period, by worked time.
            long weekInPeriod = week.stream().filter(Day::inPeriod).mapToLong(Day::workedMinutes).sum();
            long weekTotalMinutes = week.stream().mapToLong(Day::workedMinutes).sum();
            if (weekTotalMinutes > 0) topUp += (int) Math.round(weekMinWageShortC * weekInPeriod / weekTotalMinutes);
        }
        int subtotal = piece + downtime + rest + overtime + bonus + topUp;
        int guarantee = 0;
        if (terms.guaranteePercent() != null) {
            int floor = terms.guaranteePercent().multiply(BigDecimal.valueOf(revenue)).setScale(0, RoundingMode.HALF_UP).intValue();
            guarantee = Math.max(0, floor - subtotal);
        }
        return new Result(piece, downtime, rest, overtime, bonus, topUp, guarantee, subtotal + guarantee, revenue,
                periodMinutes, lines);
    }
}
