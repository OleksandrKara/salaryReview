package com.salonreview.timecards;

import com.salonreview.timecards.TimecardDtos.BreakQuestionDto;
import com.salonreview.timecards.TimecardTypes.BreakKind;
import com.salonreview.timecards.TimecardTypes.DayAnalysis;
import com.salonreview.timecards.TimecardTypes.DayTimecard;
import com.salonreview.timecards.TimecardTypes.FindingCode;
import com.salonreview.timecards.TimecardTypes.TimeSpan;
import com.salonreview.timecards.TimecardTypes.TimecardBreak;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * Which required breaks are already visible in the day's pauses, and which still need a yes or no from the worker.
 * Meals are judged by {@link CaWagePolicy} itself. For rests, a pause of at least the rest length (10 minutes)
 * covers the rest of the stretch next to it; only a stretch still short of its rests is asked about. Pure, no I/O.
 */
final class ObviousBreaks {

    private ObviousBreaks() {}

    /**
     * @param restsCovered rests the pauses account for, passed to the policy as evidence
     * @param mealPause    the pause that serves as the meal, when one is required and visible
     * @param restPauses   the pauses counted as rests
     * @param asked        stretches that still need a rest question, one entry per question
     */
    record Rests(int restsRequired, int restsCovered, TimeSpan mealPause, List<TimeSpan> restPauses, List<TimeSpan> asked) {}

    /**
     * @param answered breaks the worker declared in her answers; they are not pauses seen in the times, so they are
     *                 left out here (otherwise answering a question would change which questions exist)
     */
    static Rests plan(List<DayTimecard> cards, long paidMinutes, Set<TimeSpan> answered, CaWageRules rules) {
        return plan(cards, paidMinutes, answered, rules, false, false);
    }

    /** From this work date a meal pause is a meal only: the paid rest needs its own pause (see {@code mealSeparate}). */
    static final java.time.LocalDate MEAL_SEPARATE_FROM = java.time.LocalDate.of(2026, 12, 16);

    static boolean mealSeparate(java.time.LocalDate date) {
        return date != null && !date.isBefore(MEAL_SEPARATE_FROM);
    }

    /**
     * @param mealSeparate the pause that serves as the required meal is 30 unbroken unpaid minutes and cannot also be a
     *                     paid rest: it covers a rest only when it is long enough for both, meal plus rest (40 minutes).
     *                     Days before {@link #MEAL_SEPARATE_FROM} keep the earlier reading, so approved days do not move.
     * @param waiver       the day's meal is waived, so no pause has to be a meal and the rule above does not apply
     */
    static Rests plan(List<DayTimecard> cards, long paidMinutes, Set<TimeSpan> answered, CaWageRules rules,
                      boolean mealSeparate, boolean waiver) {
        List<TimeSpan> unpaid = new ArrayList<>();
        List<TimeSpan> recordedRests = new ArrayList<>();
        List<DayTimecard> sorted = cards.stream().sorted(Comparator.comparing(c -> c.span().start())).toList();
        for (int i = 0; i < sorted.size(); i++) {
            DayTimecard c = sorted.get(i);
            for (TimecardBreak b : c.breaks()) {
                if (answered.contains(b.span())) continue;
                (b.kind() == BreakKind.UNPAID ? unpaid : recordedRests).add(b.span());
            }
            if (i > 0 && c.span().start().isAfter(sorted.get(i - 1).span().end())) {
                unpaid.add(new TimeSpan(sorted.get(i - 1).span().end(), c.span().start()));
            }
        }
        unpaid.sort(Comparator.comparing(TimeSpan::start));
        List<TimeSpan> pauses = unpaid.stream().filter(u -> u.minutes() >= rules.restMinutes()).toList();
        TimeSpan meal = mealPause(sorted, unpaid, paidMinutes, rules);
        boolean mealOnly = mealSeparate && meal != null && TimecardDayService.mealsRequired(paidMinutes, waiver) > 0
                && meal.minutes() < rules.mealMinutes() + rules.restMinutes();
        // The pauses that can stand for a paid rest: all of them, except a meal pause too short to hold a rest as well.
        List<TimeSpan> restCapable = mealOnly ? pauses.stream().filter(p -> !p.equals(meal)).toList() : pauses;

        List<TimeSpan> stretches = new ArrayList<>();
        if (!sorted.isEmpty()) {
            Instant cursor = sorted.get(0).span().start();
            Instant end = sorted.stream().map(c -> c.span().end()).max(Comparator.naturalOrder()).orElseThrow();
            for (TimeSpan p : pauses) {
                if (p.start().isAfter(cursor)) stretches.add(new TimeSpan(cursor, p.start()));
                cursor = p.end();
            }
            if (end.isAfter(cursor)) stretches.add(new TimeSpan(cursor, end));
        }

        int required = rules.restsRequired(paidMinutes);
        int n = stretches.size();
        int[] needs = new int[n];
        for (int i = 0; i < n; i++) {
            TimeSpan s = stretches.get(i);
            long worked = s.minutes() - unpaid.stream().filter(u -> s.overlaps(u)).mapToLong(TimeSpan::minutes).sum();
            long recorded = recordedRests.stream().filter(s::overlaps).count();
            needs[i] = (int) Math.max(0, rules.restsRequired(worked) - recorded);
        }
        // Each pause covers one rest of a stretch next to it: the one before it first, otherwise the one after.
        for (TimeSpan p : restCapable) {
            for (int i = 0; i < n; i++) {
                if (needs[i] > 0 && (stretches.get(i).end().equals(p.start()) || stretches.get(i).start().equals(p.end()))) {
                    needs[i]--;
                    break;
                }
            }
        }
        List<TimeSpan> asked = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (int k = 0; k < needs[i]; k++) asked.add(stretches.get(i));
        }
        int open = Math.max(0, required - recordedRests.size());
        int unexplained = Math.max(0, open - restCapable.size());
        List<TimeSpan> longestFirst = stretches.stream()
                .sorted(Comparator.comparingLong(TimeSpan::minutes).reversed()).toList();
        for (int i = 0; asked.size() < unexplained && !longestFirst.isEmpty(); i++) {
            asked.add(longestFirst.get(i % longestFirst.size()));
        }
        if (asked.size() > open) {
            asked.sort(Comparator.comparingLong(TimeSpan::minutes).reversed());
            asked = new ArrayList<>(asked.subList(0, open));
        }
        asked.sort(Comparator.comparing(TimeSpan::start));

        return new Rests(required, open - asked.size(), meal,
                restCapable.stream().limit(open - asked.size()).toList(), asked);
    }

    /** The first pause of meal length that starts before the end of the 5th hour of work, the policy's own test. */
    private static TimeSpan mealPause(List<DayTimecard> cards, List<TimeSpan> unpaid, long paid, CaWageRules rules) {
        if (cards.isEmpty() || paid <= rules.mealRequiredAfterMinutes()) return null;
        Instant start = cards.get(0).span().start();
        long off = 0;
        for (TimeSpan u : unpaid) {
            long worked = Duration.between(start, u.start()).toMinutes() - off;
            if (u.minutes() >= rules.mealMinutes() && worked <= rules.mealRequiredAfterMinutes()) return u;
            off += u.minutes();
        }
        return null;
    }

    /** Questions for what the times do not show. {@code analysis} must be of the same cards without answered breaks. */
    static List<BreakQuestionDto> questions(List<DayTimecard> cards, DayAnalysis analysis, Rests rests, boolean waiver,
                                            CaWageRules rules) {
        List<BreakQuestionDto> out = new ArrayList<>();
        int meals = TimecardDayService.mealsRequired(analysis.paidMinutes(), waiver);
        boolean first = analysis.findings().stream().anyMatch(f -> f.code() == FindingCode.MEAL_MISSING);
        boolean second = analysis.findings().stream().anyMatch(f -> f.code() == FindingCode.SECOND_MEAL_MISSING);
        if (meals > 0 && (first || second)) {
            TimeSpan stretch = longStretch(cards, rules);
            for (int i = first ? 0 : 1; i < meals; i++) out.add(question("MEAL", i, null, stretch));
        }
        for (int i = 0; i < rests.asked().size(); i++) {
            TimeSpan stretch = rests.asked().get(i);
            long same = rests.asked().stream().filter(stretch::equals).count();
            long nth = rests.asked().subList(0, i).stream().filter(stretch::equals).count();
            Instant at = stretch.start().plusSeconds(Math.round(stretch.minutes() * (nth + 1.0) / (same + 1)) * 60);
            Instant end = at.plusSeconds(rules.restMinutes() * 60L);
            TimeSpan assumed = end.isAfter(stretch.end()) ? null : new TimeSpan(at, end);
            out.add(question("REST", i, assumed, stretch));
        }
        return out;
    }

    /** The longest run of work not interrupted by a pause of meal length. */
    private static TimeSpan longStretch(List<DayTimecard> cards, CaWageRules rules) {
        TimeSpan best = null;
        TimeSpan run = null;
        for (TimeSpan s : TimecardBlocks.worked(cards)) {
            run = run != null && Duration.between(run.end(), s.start()).toMinutes() < rules.mealMinutes()
                    ? new TimeSpan(run.start(), s.end()) : s;
            if (best == null || run.minutes() > best.minutes()) best = run;
        }
        return best;
    }

    private static BreakQuestionDto question(String kind, int index, TimeSpan assumed, TimeSpan stretch) {
        return new BreakQuestionDto(kind, index, assumed == null ? null : assumed.start().toString(),
                assumed == null ? null : assumed.end().toString(),
                stretch == null ? null : stretch.start().toString(), stretch == null ? null : stretch.end().toString());
    }
}
