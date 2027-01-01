package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.salonreview.timecards.PieceRateEngine.Day;
import com.salonreview.timecards.PieceRateEngine.Result;
import com.salonreview.timecards.PieceRateEngine.Terms;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PieceRateEngineTest {

    private static final Terms TERMS = new Terms(new BigDecimal("0.42"), 1850, 30, 1000, 1775, null);
    private final PieceRateEngine engine = new PieceRateEngine(new CaWagePolicy(TimecardDayService.RULES));

    private static long m(double hours) {
        return Math.round(hours * 60);
    }

    /** A Monday to Sunday week starting on {@code monday}; days not given are days off. */
    private static List<Day> week(LocalDate monday, Object[]... worked) {
        List<Day> out = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            LocalDate d = monday.plusDays(i);
            Object[] w = null;
            for (Object[] x : worked) if (((Integer) x[0]) == i) w = x;
            boolean in = w == null || w.length < 6 || (Boolean) w[5];
            out.add(w == null ? new Day(d, true, 0, 0, 0, 0)
                    : new Day(d, in, m((Double) w[1]), m((Double) w[2]), (long) ((Integer) w[3]) * 10,
                            Math.round((Double) w[4] * 100)));
        }
        return out;
    }

    private static Object[] day(int index, double worked, double productive, int rests, double revenue) {
        return new Object[] {index, worked, productive, rests, revenue};
    }

    private static Object[] outside(int index, double worked, double productive, int rests, double revenue) {
        return new Object[] {index, worked, productive, rests, revenue, false};
    }

    private static final LocalDate MON_DEC_7 = LocalDate.of(2026, 12, 7);
    private static final LocalDate MON_DEC_14 = LocalDate.of(2026, 12, 14);

    @Test
    void thePaidExampleForTheAccountantAddsUpToTheCent() {
        // Susan, December 7 to 20, 2026: the daily figures in the sample calculation sent to the CPA ($2,350.50).
        var w1 = week(MON_DEC_7, day(0, 4.23, 3.90, 0, 222), day(1, 8.55, 7.79, 1, 427), day(2, 6.82, 6.33, 0, 331),
                day(4, 11.00, 9.99, 1, 535), day(5, 8.86, 7.79, 2, 480), day(6, 10.23, 10.72, 0, 579));
        var w2 = week(MON_DEC_14, day(0, 8.28, 8.28, 0, 434), day(1, 8.40, 8.12, 1, 447), day(2, 6.84, 5.84, 2, 327),
                day(4, 6.28, 5.84, 0, 327), day(5, 7.49, 6.82, 1, 222), day(6, 9.83, 9.50, 1, 522));

        Result first = engine.compute(List.of(w1), 0, TERMS);
        Result second = engine.compute(List.of(w2), 0, TERMS);

        assertThat(first.totalCents() / 100.0).isCloseTo(1264.14, within(1.00));
        assertThat(second.totalCents() / 100.0).isCloseTo(1086.36, within(1.00));
        assertThat((first.totalCents() + second.totalCents()) / 100.0).isCloseTo(2350.50, within(1.50));
        assertThat(first.pieceCents() / 100.0).isCloseTo(1081.08, within(0.05));
        assertThat(second.pieceCents() / 100.0).isCloseTo(957.18, within(0.05));
        // Both weeks together in one call give the same as the two calls.
        Result both = engine.compute(List.of(w1, w2), 0, TERMS);
        assertThat(both.totalCents()).isCloseTo(first.totalCents() + second.totalCents(), within(2));
        assertThat(both.pieceCents()).isEqualTo(first.pieceCents() + second.pieceCents());
    }

    @Test
    void aShortDayIsThePercentagePlusDowntimeAtTheFixedRate() {
        // 4 hours at work, 3 on appointments, revenue $300: 42% is $126.00 and the extra hour of downtime is $18.50.
        Result r = engine.compute(List.of(week(MON_DEC_7, day(0, 4.0, 3.0, 0, 300))), 0, TERMS);
        assertThat(r.pieceCents()).isEqualTo(12600);
        assertThat(r.downtimeCents()).isEqualTo(1850);
        assertThat(r.restCents()).isZero();
        assertThat(r.overtimeCents()).isZero();
        assertThat(r.totalCents()).isEqualTo(14450);
    }

    @Test
    void aRestIsPaidAtTheWeeksAveragePayPerHour() {
        // 8 hours at work, of which 10 minutes rest, 7 hours on appointments: downtime 50 minutes.
        Result r = engine.compute(List.of(week(MON_DEC_7, day(0, 8.0, 7.0, 1, 400))), 0, TERMS);
        assertThat(r.pieceCents()).isEqualTo(16800);
        double downtime = (8.0 - 7.0 - 10 / 60.0) * 1850;
        assertThat(r.downtimeCents()).isEqualTo((int) Math.round(downtime));
        double avg = (16800 + downtime) / (8.0 - 10 / 60.0);
        assertThat(r.restCents()).isEqualTo((int) Math.round(avg * 10 / 60.0));
    }

    @Test
    void overtimeIsHalfTheRegularRateBecauseTheStraightTimeIsAlreadyPaid() {
        // 10 hours in a day: two hours over eight. Revenue $500, all on appointments, no rests.
        Result r = engine.compute(List.of(week(MON_DEC_7, day(0, 10.0, 10.0, 0, 500))), 0, TERMS);
        double regularRate = 21000 / 10.0;
        assertThat(r.overtimeCents()).isEqualTo((int) Math.round(regularRate * 2 * 0.5));
    }

    @Test
    void timeAfterTwelveHoursAddsAFullRegularRate() {
        Result r = engine.compute(List.of(week(MON_DEC_7, day(0, 13.0, 13.0, 0, 650))), 0, TERMS);
        double regularRate = 27300 / 13.0;
        assertThat(r.overtimeCents()).isEqualTo((int) Math.round(regularRate * (4 * 0.5 + 1 * 1.0)));
    }

    @Test
    void theVolumeBonusCountsOnlyServicesOverTheThresholdAndIsInTheTotal() {
        var w = week(MON_DEC_7, day(0, 4.0, 3.0, 0, 300));
        assertThat(engine.compute(List.of(w), 30, TERMS).bonusCents()).isZero();
        assertThat(engine.compute(List.of(w), 35, TERMS).bonusCents()).isEqualTo(5000);
        assertThat(engine.compute(List.of(w), 35, TERMS).totalCents()).isEqualTo(14450 + 5000);
    }

    @Test
    void theBonusRaisesTheRegularRateSoOvertimeIsHigher() {
        var w = week(MON_DEC_7, day(0, 10.0, 10.0, 0, 500));
        int without = engine.compute(List.of(w), 30, TERMS).overtimeCents();
        int with = engine.compute(List.of(w), 40, TERMS).overtimeCents();
        assertThat(with).isGreaterThan(without);
        // The bonus of $100 over 10 hours adds $10 an hour to the regular rate: two hours at half of it is $10.
        assertThat(with - without).isEqualTo(1000);
    }

    @Test
    void aWeekWhereThePercentageIsBelowMinimumWageIsToppedUp() {
        // 3 hours on appointments for $60 revenue: 42% is $25.20, the minimum for 3 hours at $17.75 is $53.25.
        Result r = engine.compute(List.of(week(MON_DEC_7, day(0, 3.0, 3.0, 0, 60))), 0, TERMS);
        assertThat(r.pieceCents()).isEqualTo(2520);
        assertThat(r.minimumTopUpCents()).isEqualTo(5325 - 2520);
    }

    @Test
    void noTopUpWhenThePercentageAlreadyClearsTheMinimum() {
        Result r = engine.compute(List.of(week(MON_DEC_7, day(0, 3.0, 3.0, 0, 300))), 0, TERMS);
        assertThat(r.minimumTopUpCents()).isZero();
    }

    @Test
    void theGuaranteeAddsOnlyWhatIsMissingFromAShareOfRevenue() {
        Terms guaranteed = new Terms(new BigDecimal("0.42"), 1850, 30, 1000, 1775, new BigDecimal("0.45"));
        // $300 revenue: 45% is $135.00, the pay without it is $144.50, so nothing is added.
        var w = week(MON_DEC_7, day(0, 4.0, 3.0, 0, 300));
        assertThat(engine.compute(List.of(w), 0, guaranteed).guaranteeTopUpCents()).isZero();
        // $500 revenue in 2 hours: pay is 42% of it, $210, and 45% is $225.
        var rich = week(MON_DEC_7, day(0, 2.0, 2.0, 0, 500));
        Result r = engine.compute(List.of(rich), 0, guaranteed);
        assertThat(r.guaranteeTopUpCents()).isEqualTo(22500 - 21000);
        assertThat(r.totalCents()).isEqualTo(22500);
    }

    @Test
    void daysOutsideThePeriodCountTowardOvertimeButEarnNothingThisPeriod() {
        // Mon to Sat outside the period at 8 hours each (48h), Sunday inside: the whole Sunday is overtime.
        var w = week(MON_DEC_7,
                outside(0, 8.0, 8.0, 0, 400), outside(1, 8.0, 8.0, 0, 400), outside(2, 8.0, 8.0, 0, 400),
                outside(3, 8.0, 8.0, 0, 400), outside(4, 8.0, 8.0, 0, 400), outside(5, 8.0, 8.0, 0, 400),
                day(6, 4.0, 4.0, 0, 200));
        Result r = engine.compute(List.of(w), 0, TERMS);
        assertThat(r.days()).hasSize(1);
        assertThat(r.pieceCents()).isEqualTo(8400);
        assertThat(r.overtimeCents()).isGreaterThan(0);
        assertThat(r.revenueCents()).isEqualTo(20000);
        assertThat(r.workedMinutes()).isEqualTo(240);
    }

    @Test
    void aDayOffEarnsNothingAndNeverThrows() {
        Result r = engine.compute(List.of(week(MON_DEC_7)), 0, TERMS);
        assertThat(r.totalCents()).isZero();
        assertThat(r.days()).hasSize(7);
    }

    @Test
    void aWeekMustHaveSevenDays() {
        var short6 = new ArrayList<>(week(MON_DEC_7));
        short6.remove(6);
        assertThatThrownBy(() -> engine.compute(List.of(short6), 0, TERMS)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void productiveTimeNeverExceedsWorkedTimeMinusRest() {
        // Overlapping double bookings can make appointment time longer than the day: downtime is then zero, not negative.
        Result r = engine.compute(List.of(week(MON_DEC_7, day(0, 4.0, 6.0, 0, 300))), 0, TERMS);
        assertThat(r.downtimeCents()).isZero();
    }
}
