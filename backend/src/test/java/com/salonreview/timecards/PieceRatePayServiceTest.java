package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.salonreview.square.SettlementPreviewService;
import com.salonreview.timecards.PieceRatePayService.DayFacts;
import com.salonreview.timecards.PieceRatePayService.ProviderPay;
import com.salonreview.timecards.PieceRateEngine.Terms;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class PieceRatePayServiceTest {

    private static final Terms TERMS = new Terms(new BigDecimal("0.42"), 1850, 30, 1000, 1775, null);
    private static final LocalDate FROM = LocalDate.of(2026, 12, 16);
    private static final LocalDate TO = LocalDate.of(2026, 12, 31);

    private final PieceRatePayService service = new PieceRatePayService(mock(JdbcTemplate.class),
            mock(TimecardDayService.class), mock(SettlementPreviewService.class), mock(PayTermsService.class));

    /** Mon Dec 14 to Sun Jan 3: the weeks around December 16 to 31. */
    private static List<DayFacts> weeksWith(DayFacts... some) {
        List<DayFacts> out = new ArrayList<>();
        for (LocalDate d = LocalDate.of(2026, 12, 14); !d.isAfter(LocalDate.of(2027, 1, 3)); d = d.plusDays(1)) {
            DayFacts found = null;
            for (DayFacts f : some) if (f.date().equals(d)) found = f;
            out.add(found != null ? found : new DayFacts(d, 0, 0, 0, 0, true, false, false, 0));
        }
        return out;
    }

    private static DayFacts day(String date, int workedMin, int productiveMin, long revenueCents, boolean approved,
                                boolean meal, boolean rest) {
        return new DayFacts(LocalDate.parse(date), workedMin, productiveMin, 0, revenueCents, approved, meal, rest, 0);
    }

    private ProviderPay run(List<DayFacts> facts, int counted, long tips) {
        return service.compute(8L, "Susan Alieva", FROM, TO, facts, counted, TERMS, "GROSS", tips, 0, new ArrayList<>());
    }

    @Test
    void wagesAreTheEngineTotalPlusPremiumsAndTipsAreAddedInFull() {
        var facts = weeksWith(day("2026-12-17", 240, 180, 30000, true, false, false));
        ProviderPay p = run(facts, 0, 12345);
        assertThat(p.engine().totalCents()).isEqualTo(14450);
        assertThat(p.wagesCents()).isEqualTo(14450);
        assertThat(p.tipsCents()).isEqualTo(12345);
        assertThat(p.totalCents()).isEqualTo(14450 + 12345);
    }

    @Test
    void aMissedMealAndRestAreEachOneHourAtThatWeeksRegularRate() {
        // 4 hours at work, 3 on appointments, $300: pay 144.50 over 4 hours, regular rate $36.125 an hour.
        var facts = weeksWith(day("2026-12-17", 240, 180, 30000, true, true, true));
        ProviderPay p = run(facts, 0, 0);
        int rate = (int) Math.round(14450 / 4.0);
        assertThat(p.mealPremiumCents()).isEqualTo(rate);
        assertThat(p.restPremiumCents()).isEqualTo(rate);
        assertThat(p.wagesCents()).isEqualTo(14450 + 2 * rate);
    }

    @Test
    void premiumsAndUnapprovedDaysOutsideThePeriodAreNotCounted() {
        // Dec 14 is before the period: unapproved and with a missed meal, but not this period's business.
        var facts = weeksWith(day("2026-12-14", 240, 180, 30000, false, true, false),
                day("2026-12-17", 240, 180, 30000, true, false, false));
        ProviderPay p = run(facts, 0, 0);
        assertThat(p.mealPremiumCents()).isZero();
        assertThat(p.unapprovedDays()).isZero();
        assertThat(p.engine().revenueCents()).isEqualTo(30000);
    }

    @Test
    void anUnapprovedWorkedDayInThePeriodIsCountedAndADayOffIsNot() {
        var facts = weeksWith(day("2026-12-17", 240, 180, 30000, false, false, false),
                day("2026-12-18", 0, 0, 0, false, false, false));
        assertThat(run(facts, 0, 0).unapprovedDays()).isEqualTo(1);
    }

    @Test
    void theVolumeBonusComesFromTheCountedServicesOfThePeriod() {
        var facts = weeksWith(day("2026-12-17", 240, 180, 30000, true, false, false));
        assertThat(run(facts, 37, 0).engine().bonusCents()).isEqualTo(7000);
    }

    @Test
    void productiveTimeIsTheUnionOfAppointmentBlocksOnly() {
        Instant t0 = Instant.parse("2026-12-17T17:00:00Z");
        var a = new TimecardBlocks.Block("a", t0, t0.plusSeconds(3600), TimecardBlocks.APPOINTMENT, null, null);
        var overlap = new TimecardBlocks.Block("b", t0.plusSeconds(1800), t0.plusSeconds(5400), TimecardBlocks.APPOINTMENT, null, null);
        var custom = new TimecardBlocks.Block("c", t0.plusSeconds(7200), t0.plusSeconds(10800), TimecardBlocks.CUSTOM, null, null);
        assertThat(PieceRatePayService.productiveMinutes(List.of(a, overlap, custom))).isEqualTo(90);
        assertThat(PieceRatePayService.productiveMinutes(List.of())).isZero();
    }

    @Test
    void theCsvHasTheSummaryThenTheDaysAndNamesAProviderWithoutTerms() {
        var facts = weeksWith(day("2026-12-17", 240, 180, 30000, true, false, false));
        ProviderPay p = run(facts, 0, 5000);
        ProviderPay none = new ProviderPay(9L, "No Terms", FROM.toString(), TO.toString(), false, 0, null, null, 0, 0, 0, 0, 0, 0, 0, 0, List.of());
        String csv = service.csv(new PieceRatePayService.Summary(FROM.toString(), TO.toString(), false, List.of(p, none)));
        assertThat(csv).startsWith("Period,Provider,Worked hours,Service revenue,Percent,Percentage pay");
        assertThat(csv).contains("2026-12-16 to 2026-12-31,Susan Alieva,4.00,300.00,42.00%,126.00,18.50,0.00,0.00,0.00,0.00,0.00,0.00,0.00,144.50,50.00,194.50,0,0");
        assertThat(csv).contains("No Terms,no pay terms");
        assertThat(csv).contains("Susan Alieva,2026-12-17,4.00,300.00,126.00,18.50,0.00,0.00,144.50");
    }
}
