package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.timecards.TimecardBlocks.Block;
import com.salonreview.timecards.TimecardDtos.BreakQuestionDto;
import com.salonreview.timecards.TimecardTypes.DayAnalysis;
import com.salonreview.timecards.TimecardTypes.DayInput;
import com.salonreview.timecards.TimecardTypes.DayTimecard;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Which questions the block times still leave open, and that premiums neither vanish nor appear. */
class ObviousBreaksTest {

    private static final CaWageRules RULES = CaWageRules.defaults();
    private static final CaWagePolicy POLICY = new CaWagePolicy(RULES);
    private static final LocalDate D = LocalDate.of(2026, 12, 8);

    private static Instant at(String hhmm) {
        return LocalDateTime.of(D, LocalTime.parse(hhmm)).atZone(RULES.zone()).toInstant();
    }

    private static List<DayTimecard> day(String... spans) {
        List<Block> blocks = new ArrayList<>();
        for (String s : spans) {
            String[] p = s.split("-");
            blocks.add(new Block("k" + blocks.size(), at(p[0]), at(p[1]), TimecardBlocks.APPOINTMENT, null, null));
        }
        return TimecardBlocks.toCards(blocks);
    }

    private record Result(List<String> questions, ObviousBreaks.Rests rests, DayAnalysis analysis) {}

    private static Result now(boolean waiver, String... spans) {
        List<DayTimecard> cards = day(spans);
        DayAnalysis a = POLICY.analyzeDay(new DayInput(D, cards, waiver, false, 0, null), 1850);
        ObviousBreaks.Rests rests = ObviousBreaks.plan(cards, a.paidMinutes(), Set.of(), RULES);
        List<BreakQuestionDto> qs = ObviousBreaks.questions(cards, a, rests, waiver, RULES);
        DayAnalysis shown = POLICY.analyzeDay(new DayInput(D, cards, waiver, false, rests.restsCovered(), null), 1850);
        return new Result(qs.stream().map(ObviousBreaksTest::text).toList(), rests, shown);
    }

    private static String text(BreakQuestionDto q) {
        DateTimeFormatter f = DateTimeFormatter.ofPattern("HH:mm").withZone(RULES.zone());
        return q.kind() + " " + f.format(Instant.parse(q.stretchStart())) + "-" + f.format(Instant.parse(q.stretchEnd()));
    }

    /** What the previous flow asked for an auto-proposed day: every break the paid length requires. */
    private static long before(String kind, String... spans) {
        List<DayTimecard> cards = day(spans);
        DayAnalysis a = POLICY.analyzeDay(new DayInput(D, cards, false, false, 0, null), 1850);
        return TimecardDayService.breakQuestions(cards, a, a.paidMinutes(), true, false).stream()
                .filter(q -> q.kind().equals(kind)).count();
    }

    @Test
    @DisplayName("December 8 as booked: one continuous 10.5 h stretch, everything still has to be asked")
    void december8AsBooked() {
        String[] d = {"08:45-13:15", "13:15-16:15", "16:15-19:15"};
        assertThat(now(false, d).questions()).containsExactly("MEAL 08:45-19:15", "MEAL 08:45-19:15",
                "REST 08:45-19:15", "REST 08:45-19:15", "REST 08:45-19:15");
        assertThat(before("MEAL", d)).isEqualTo(2);
        assertThat(before("REST", d)).isEqualTo(3);
    }

    @Test
    @DisplayName("December 8, first appointment finished at 10:45: no meal question, one rest question")
    void december8FinishedEarly() {
        String[] d = {"08:45-10:45", "13:15-16:15", "16:15-19:15"};
        Result r = now(false, d);
        assertThat(r.questions()).containsExactly("REST 13:15-19:15");
        assertThat(r.rests().mealPause().minutes()).isEqualTo(150);
        assertThat(r.rests().restsCovered()).isEqualTo(1);
        assertThat(r.analysis().mealPremium()).isFalse();
        assertThat(before("MEAL", d)).isEqualTo(1);
        assertThat(before("REST", d)).isEqualTo(2);
    }

    @Test
    @DisplayName("October 8 (7:45-14:15, 17:15-20:15): meal premium stays, the 3 h pause covers one rest of two")
    void october8() {
        String[] d = {"07:45-14:15", "17:15-20:15"};
        Result r = now(false, d);
        assertThat(r.questions()).containsExactly("MEAL 07:45-14:15", "REST 07:45-14:15");
        assertThat(r.analysis().mealPremium()).isTrue();
        assertThat(r.analysis().restsRequired()).isEqualTo(2);
        assertThat(r.analysis().restsEvidenced()).isEqualTo(1);
        assertThat(before("MEAL", d)).isEqualTo(1);
        assertThat(before("REST", d)).isEqualTo(2);
    }

    @Test
    @DisplayName("October 30 (13:45-20:15 without a pause): nothing is obvious, same questions and premium as before")
    void october30() {
        String[] d = {"13:45-20:15"};
        Result r = now(false, d);
        assertThat(r.questions()).containsExactly("MEAL 13:45-20:15", "REST 13:45-20:15", "REST 13:45-20:15");
        assertThat(r.analysis().mealPremium()).isTrue();
        assertThat(r.analysis().restsEvidenced()).isZero();
        assertThat(before("MEAL", d) + before("REST", d)).isEqualTo(3);
    }

    @Test
    @DisplayName("a meal pause is 30 minutes: 30 is enough, 29 is not")
    void mealPauseLength() {
        assertThat(now(false, "09:00-12:00", "12:30-15:30").questions()).noneMatch(q -> q.startsWith("MEAL"));
        assertThat(now(false, "09:00-12:00", "12:29-15:30").questions()).anyMatch(q -> q.startsWith("MEAL"));
    }

    @Test
    @DisplayName("the pause must start before the end of the 5th hour of work")
    void mealPauseWindow() {
        assertThat(now(false, "09:00-14:00", "14:30-16:00").questions()).noneMatch(q -> q.startsWith("MEAL"));
        assertThat(now(false, "09:00-14:01", "14:31-16:00").questions()).anyMatch(q -> q.startsWith("MEAL"));
    }

    @Test
    @DisplayName("5 hours or less never asks about a meal; a waiver removes it up to 6 hours")
    void shortDays() {
        assertThat(now(false, "09:00-12:00").questions()).isEmpty();
        assertThat(now(false, "09:00-14:00").questions()).containsExactly("REST 09:00-14:00");
        assertThat(now(true, "09:00-15:00").questions()).containsExactly("REST 09:00-15:00");
        assertThat(now(false, "09:00-11:00", "13:00-14:00").questions()).isEmpty();
    }

    @Test
    @DisplayName("a rest pause is 10 minutes: 10 covers, 9 does not")
    void restPauseLength() {
        assertThat(now(false, "09:00-11:00", "11:10-13:00").questions()).isEmpty();
        assertThat(now(false, "09:00-11:00", "11:09-13:00").questions()).containsExactly("REST 09:00-13:00");
    }

    @Test
    @DisplayName("two short pauses cover both rests; nothing is asked")
    void everythingObvious() {
        Result r = now(false, "08:00-11:00", "12:00-14:30", "14:45-17:00");
        assertThat(r.questions()).isEmpty();
        assertThat(r.rests().restsCovered()).isEqualTo(2);
        assertThat(r.analysis().findings()).extracting(f -> f.code().name())
                .doesNotContain("REST_MISSING", "MEAL_MISSING", "MEAL_PREMIUM_OWED");
    }

    @Test
    @DisplayName("an 8 h stretch next to pauses is asked about once, for that stretch only")
    void longStretchBesidePauses() {
        assertThat(now(false, "06:00-14:00", "15:00-16:00", "17:00-18:00").questions())
                .contains("REST 06:00-14:00").filteredOn(q -> q.startsWith("REST")).hasSize(1);
    }

    @Test
    @DisplayName("two 4 h stretches and one pause: the pause covers one, the other is asked")
    void secondStretch() {
        assertThat(now(false, "08:00-12:00", "13:00-17:00").questions()).containsExactly("REST 13:00-17:00");
    }

    // ---- a meal pause is a meal only, from 16 Dec (earlier days keep the earlier reading) ----

    private static ObviousBreaks.Rests plan(boolean separate, boolean waiver, String... spans) {
        List<DayTimecard> cards = day(spans);
        DayAnalysis a = POLICY.analyzeDay(new DayInput(D, cards, waiver, false, 0, null), 1850);
        return ObviousBreaks.plan(cards, a.paidMinutes(), Set.of(), RULES, separate, waiver);
    }

    @Test
    @DisplayName("the effective date: 15 Dec keeps the earlier reading, 16 Dec on a meal pause is a meal only")
    void effectiveDate() {
        assertThat(ObviousBreaks.mealSeparate(LocalDate.of(2026, 12, 15))).isFalse();
        assertThat(ObviousBreaks.mealSeparate(LocalDate.of(2026, 12, 16))).isTrue();
        assertThat(ObviousBreaks.mealSeparate(null)).isFalse();
    }

    @Test
    @DisplayName("two 30 minute pauses on a 9 h day: the meal pause is no rest any more, only the other one is; one rest is asked")
    void thirtyMinuteMealIsNotARest() {
        String[] day = {"09:00-13:00", "13:30-16:00", "16:30-19:00"};
        ObviousBreaks.Rests before = plan(false, false, day);
        assertThat(before.restsCovered()).isEqualTo(2); // the earlier reading, approved days stay as they were
        ObviousBreaks.Rests after = plan(true, false, day);
        assertThat(after.restsRequired()).isEqualTo(2);
        assertThat(after.restsCovered()).isEqualTo(1);
        assertThat(after.asked()).hasSize(1);
        assertThat(after.restPauses()).hasSize(1);
        assertThat(after.restPauses().get(0).start()).isEqualTo(at("16:00"));
        assertThat(after.mealPause().start()).isEqualTo(at("13:00"));
    }

    @Test
    @DisplayName("a 40 minute meal pause holds both the 30 minute meal and a paid rest; a 55 minute one too")
    void fortyMinutesHoldsBoth() {
        ObviousBreaks.Rests forty = plan(true, false, "09:00-12:30", "13:10-17:30"); // 40 min pause, 8 h paid
        assertThat(forty.restsCovered()).isEqualTo(1);
        assertThat(forty.restPauses()).hasSize(1);
        ObviousBreaks.Rests thirtyNine = plan(true, false, "09:00-12:30", "13:09-17:30");
        assertThat(thirtyNine.restsCovered()).isZero();
        ObviousBreaks.Rests long2 = plan(true, false, "09:45-12:05", "13:30-15:40", "17:00-21:05"); // 85 and 80 minute pauses
        assertThat(long2.restsCovered()).isEqualTo(2);
    }

    @Test
    @DisplayName("a day whose meal is waived: the 30 minute pause is not a required meal, so it still counts as the rest")
    void waivedDayKeepsThePauseAsARest() {
        ObviousBreaks.Rests rests = plan(true, true, "09:15-12:30", "13:00-15:20"); // 5 h 35 paid, waiver
        assertThat(rests.restsCovered()).isEqualTo(1);
        assertThat(rests.restPauses()).hasSize(1);
    }

    @Test
    @DisplayName("a rest-only pause of 10 minutes still counts as before")
    void shortPauseIsARest() {
        ObviousBreaks.Rests rests = plan(true, true, "14:45-17:50", "18:00-19:45");
        assertThat(rests.restsCovered()).isEqualTo(1);
    }
}
