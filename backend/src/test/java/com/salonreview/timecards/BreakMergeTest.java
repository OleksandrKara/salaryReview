package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.timecards.TimecardTypes.BreakKind;
import com.salonreview.timecards.TimecardTypes.TimeSpan;
import com.salonreview.timecards.TimecardTypes.TimecardBreak;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class BreakMergeTest {

    private static final Instant BASE = Instant.parse("2026-12-31T22:00:00Z");

    private static Instant at(int minutes) {
        return BASE.plusSeconds(minutes * 60L);
    }

    private static TimecardBreak meal(int from, int to) {
        return new TimecardBreak(new TimeSpan(at(from), at(to)), BreakKind.UNPAID);
    }

    private static TimecardBreak rest(int from, int to) {
        return new TimecardBreak(new TimeSpan(at(from), at(to)), BreakKind.PAID_REST);
    }

    @Test
    void aLongerMealSwallowsTheShorterPauseItOverlaps() {
        // The calendar shows a 20 minute pause (10 to 30); the worker says her lunch ran 30 minutes from 10.
        var out = BreakMerge.apply(List.of(meal(10, 30)), List.of(meal(10, 40)));
        assertThat(out).containsExactly(meal(10, 40));
    }

    @Test
    void aMealEarlierThanThePauseAlsoCoversIt() {
        var out = BreakMerge.apply(List.of(meal(10, 30)), List.of(meal(0, 20)));
        assertThat(out).containsExactly(meal(0, 30));
    }

    @Test
    void aRestInsideAPauseSplitsThePause() {
        var out = BreakMerge.apply(List.of(meal(0, 30)), List.of(rest(10, 20)));
        assertThat(out).containsExactly(meal(0, 10), rest(10, 20), meal(20, 30));
    }

    @Test
    void aSeenRestInsideADeclaredMealIsNotKeptTwice() {
        var out = BreakMerge.apply(List.of(rest(10, 20)), List.of(meal(0, 30)));
        assertThat(out).containsExactly(meal(0, 30));
    }

    @Test
    void breaksThatDoNotTouchStayAsTheyAre() {
        var out = BreakMerge.apply(List.of(meal(0, 20)), List.of(rest(60, 70)));
        assertThat(out).containsExactly(meal(0, 20), rest(60, 70));
    }
}
