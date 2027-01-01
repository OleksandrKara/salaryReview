package com.salonreview.timecards;

import com.salonreview.timecards.TimecardTypes.BreakKind;
import com.salonreview.timecards.TimecardTypes.TimeSpan;
import com.salonreview.timecards.TimecardTypes.TimecardBreak;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Puts the breaks a worker declared together with the pauses already visible in her times, so that saying "my lunch was
 * 30 minutes" when the calendar showed a 20 minute pause does not fail with an overlap error. What the worker declared
 * wins: a declared meal swallows the pause it overlaps (the next client waited), a declared rest cuts out of a pause.
 * Pure, no I/O.
 */
final class BreakMerge {

    private BreakMerge() {}

    static List<TimecardBreak> apply(List<TimecardBreak> seen, List<TimecardBreak> declared) {
        List<TimecardBreak> dec = new ArrayList<>(declared);
        List<TimecardBreak> out = new ArrayList<>();
        for (TimecardBreak s : seen) {
            List<TimeSpan> pieces = new ArrayList<>(List.of(s.span()));
            boolean dropped = false;
            for (int i = 0; i < dec.size() && !dropped; i++) {
                TimecardBreak d = dec.get(i);
                if (!s.span().overlaps(d.span())) continue;
                if (s.kind() == d.kind()) {
                    // The declared break replaces the seen one; two meals become one stretch covering both.
                    if (s.kind() == BreakKind.UNPAID) {
                        Instant from = s.span().start().isBefore(d.span().start()) ? s.span().start() : d.span().start();
                        Instant to = s.span().end().isAfter(d.span().end()) ? s.span().end() : d.span().end();
                        dec.set(i, new TimecardBreak(new TimeSpan(from, to), BreakKind.UNPAID));
                    }
                    dropped = true;
                } else if (s.kind() == BreakKind.PAID_REST) {
                    // A rest inside the declared meal is part of the meal, not a second break.
                    dropped = true;
                } else {
                    pieces = subtract(pieces, d.span());
                }
            }
            if (dropped) continue;
            for (TimeSpan p : pieces) out.add(new TimecardBreak(p, s.kind()));
        }
        out.addAll(dec);
        out.sort(Comparator.comparing(b -> b.span().start()));
        return out;
    }

    private static List<TimeSpan> subtract(List<TimeSpan> pieces, TimeSpan cut) {
        List<TimeSpan> out = new ArrayList<>();
        for (TimeSpan p : pieces) {
            if (!p.overlaps(cut)) {
                out.add(p);
                continue;
            }
            if (p.start().isBefore(cut.start())) out.add(new TimeSpan(p.start(), cut.start()));
            if (p.end().isAfter(cut.end())) out.add(new TimeSpan(cut.end(), p.end()));
        }
        return out;
    }
}
