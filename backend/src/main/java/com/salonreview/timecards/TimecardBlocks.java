package com.salonreview.timecards;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.salonreview.timecards.TimecardTypes.AppointmentStatus;
import com.salonreview.timecards.TimecardTypes.BreakKind;
import com.salonreview.timecards.TimecardTypes.DayTimecard;
import com.salonreview.timecards.TimecardTypes.TimeSpan;
import com.salonreview.timecards.TimecardTypes.TimecardBreak;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A work day as a list of time blocks, normally one per appointment. The day's single timecard is derived from
 * them: it spans the first start to the last end, and every pause between blocks is an unpaid break. Pure, no I/O.
 */
public final class TimecardBlocks {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final String APPOINTMENT = "APPT";
    static final String NO_SHOW = "NO_SHOW";
    static final String CUSTOM = "CUSTOM";
    /** A split piece of a recorded timecard that matches no appointment. */
    static final String RECORDED = "RECORDED";
    static final int MAX_BLOCKS = 20;
    static final int MAX_LABEL = 80;

    private TimecardBlocks() {}

    /** One of the technician's own appointment segments (consecutive segments of one booking are one source). */
    public record Source(String key, TimeSpan appointment, AppointmentStatus status, String customerId,
                         List<String> serviceIds) {}

    public record Block(String key, Instant start, Instant end, String kind, String label, String client) {
        long minutes() {
            return new TimeSpan(start, end).minutes();
        }

        Block span(Instant s, Instant e) {
            return new Block(key, s, e, kind, label, client);
        }
    }

    /** What is stored: the blocks plus the keys of appointment blocks the technician removed (did not work). */
    public record Saved(List<Block> blocks, List<String> removed) {}

    /** One block per appointment, exactly the times in Square (no padding; the owner asked for that 2026-12-11). A no-show gets the credit minutes from its start. Where two blocks overlap the appointment that is under way keeps its time. */
    static List<Block> draft(List<Source> sources, CaWageRules rules) {
        record Padded(Source src, Instant start, Instant end, Instant workEnd) {}
        List<Padded> padded = new ArrayList<>();
        for (Source s : sources) {
            Instant from = s.appointment().start();
            long pad = rules.padMinutes() * 60L;
            if (s.status() == AppointmentStatus.ACCEPTED) {
                padded.add(new Padded(s, from.minusSeconds(pad), s.appointment().end().plusSeconds(pad), s.appointment().end()));
            } else if (s.status() == AppointmentStatus.NO_SHOW) {
                Instant end = from.plusSeconds(rules.noShowCreditMinutes() * 60L);
                padded.add(new Padded(s, from.minusSeconds(pad), end, end));
            }
        }
        padded.sort(Comparator.comparing(Padded::start));
        List<Block> out = new ArrayList<>();
        Instant prevWorkEnd = null;
        for (Padded p : padded) {
            Instant start = p.start();
            if (!out.isEmpty()) {
                Block prev = out.get(out.size() - 1);
                if (start.isBefore(prev.end())) {
                    Instant cut = prevWorkEnd.isAfter(start) ? prevWorkEnd : start;
                    if (!p.end().isAfter(cut) || !cut.isAfter(prev.start())) {
                        // Contained in the previous block (double booking): one block, paid once.
                        if (p.end().isAfter(prev.end())) out.set(out.size() - 1, prev.span(prev.start(), p.end()));
                        if (p.workEnd().isAfter(prevWorkEnd)) prevWorkEnd = p.workEnd();
                        continue;
                    }
                    out.set(out.size() - 1, prev.span(prev.start(), cut));
                    start = cut;
                }
            }
            out.add(new Block(p.src().key(), start, p.end(),
                    p.src().status() == AppointmentStatus.NO_SHOW ? NO_SHOW : APPOINTMENT, null, null));
            prevWorkEnd = p.workEnd();
        }
        return out;
    }

    /** Saved blocks plus draft blocks for appointments the technician has neither entered nor removed. */
    static List<Block> merge(Saved saved, List<Block> draft) {
        Set<String> known = new HashSet<>(saved.removed());
        saved.blocks().forEach(b -> known.add(b.key()));
        List<Block> out = new ArrayList<>(saved.blocks());
        for (Block d : draft) {
            if (known.contains(d.key())) continue;
            Instant start = d.start();
            Instant end = d.end();
            for (Block s : saved.blocks()) {
                if (!s.start().isAfter(start) && s.end().isAfter(start)) start = s.end();
                if (s.start().isBefore(end) && s.start().isAfter(start)) end = s.start();
            }
            if (end.isAfter(start)) out.add(d.span(start, end));
        }
        out.sort(Comparator.comparing(Block::start));
        return out;
    }

    /** Blocks that touch or overlap become one stretch. */
    static List<TimeSpan> union(List<TimeSpan> spans) {
        List<TimeSpan> sorted = new ArrayList<>(spans);
        sorted.sort(Comparator.comparing(TimeSpan::start));
        List<TimeSpan> out = new ArrayList<>();
        for (TimeSpan s : sorted) {
            if (!out.isEmpty() && !s.start().isAfter(out.get(out.size() - 1).end())) {
                TimeSpan last = out.get(out.size() - 1);
                if (s.end().isAfter(last.end())) out.set(out.size() - 1, new TimeSpan(last.start(), s.end()));
            } else {
                out.add(s);
            }
        }
        return out;
    }

    static List<DayTimecard> toCards(List<Block> blocks) {
        List<TimeSpan> merged = union(blocks.stream().map(b -> new TimeSpan(b.start(), b.end())).toList());
        if (merged.isEmpty()) return List.of();
        List<TimecardBreak> gaps = new ArrayList<>();
        for (int i = 1; i < merged.size(); i++) {
            gaps.add(new TimecardBreak(new TimeSpan(merged.get(i - 1).end(), merged.get(i).start()), BreakKind.UNPAID));
        }
        return List.of(new DayTimecard(new TimeSpan(merged.get(0).start(), merged.get(merged.size() - 1).end()), gaps));
    }

    /** The paid stretches of recorded timecards: each card minus its unpaid breaks. */
    static List<TimeSpan> worked(List<DayTimecard> cards) {
        List<TimeSpan> out = new ArrayList<>();
        for (DayTimecard c : cards) {
            Instant cursor = c.span().start();
            List<TimeSpan> unpaid = c.breaks().stream().filter(b -> b.kind() == BreakKind.UNPAID).map(TimecardBreak::span)
                    .sorted(Comparator.comparing(TimeSpan::start)).toList();
            for (TimeSpan u : unpaid) {
                if (u.start().isAfter(cursor)) out.add(new TimeSpan(cursor, u.start()));
                if (u.end().isAfter(cursor)) cursor = u.end();
            }
            if (c.span().end().isAfter(cursor)) out.add(new TimeSpan(cursor, c.span().end()));
        }
        return union(out);
    }

    /** Recorded timecards (Square, or days saved in the one-interval format) shown as blocks. */
    static List<Block> fromCards(List<DayTimecard> cards, List<Block> draft) {
        List<Block> out = new ArrayList<>();
        Set<String> used = new HashSet<>();
        int n = 0;
        for (TimeSpan stretch : worked(cards)) {
            List<Block> inside = draft.stream()
                    .filter(d -> !used.contains(d.key()) && d.start().isBefore(stretch.end()) && stretch.start().isBefore(d.end()))
                    .toList();
            if (inside.isEmpty()) {
                out.add(new Block("recorded-" + n++, stretch.start(), stretch.end(), RECORDED, null, null));
                continue;
            }
            // One block per appointment, tiling the recorded stretch exactly so the paid total cannot change.
            Instant cursor = stretch.start();
            for (int i = 0; i < inside.size(); i++) {
                Block d = inside.get(i);
                Instant end = i == inside.size() - 1 ? stretch.end() : earlier(d.end(), stretch.end());
                if (!end.isAfter(cursor)) continue;
                out.add(d.span(cursor, end));
                used.add(d.key());
                cursor = end;
            }
        }
        return out;
    }

    private static Instant earlier(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    /** @return null when the blocks are fine, otherwise a message for the person entering them. */
    static String problem(List<Block> blocks, LocalDate date, ZoneId zone, Instant latestStart, Instant latestEnd) {
        if (blocks.size() > MAX_BLOCKS) return "Too many time blocks";
        Instant dayStart = date.atStartOfDay(zone).toInstant();
        Instant dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant();
        List<Block> sorted = blocks.stream().sorted(Comparator.comparing(Block::start)).toList();
        Set<String> keys = new HashSet<>();
        Block prev = null;
        for (Block b : sorted) {
            if (!keys.add(b.key())) return "The same block is listed twice";
            if (!b.end().isAfter(b.start())) return "End must be after start";
            if (b.start().isBefore(dayStart) || b.end().isAfter(dayEnd)) return "All times must be on the selected day";
            if (latestStart != null && b.start().isAfter(latestStart)) return "You cannot enter time that has not started yet";
            if (latestEnd != null && b.end().isAfter(latestEnd)) return "The end time is still in the future";
            if (prev != null && b.start().isBefore(prev.end())) return "Time blocks must not overlap";
            prev = b;
        }
        if (!sorted.isEmpty() && java.time.Duration.between(sorted.get(0).start(), prev.end()).toHours() > 16) {
            return "A day cannot be longer than 16 hours";
        }
        return null;
    }

    static boolean sameTimes(Saved a, Saved b) {
        java.util.function.Function<Saved, String> key = s -> s.blocks().stream()
                .sorted(Comparator.comparing(Block::start))
                .map(x -> x.key() + "|" + x.start() + "|" + x.end()).toList() + " " + new java.util.TreeSet<>(s.removed());
        return key.apply(a).equals(key.apply(b));
    }

    static String json(Saved saved) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode arr = root.putArray("blocks");
        for (Block b : saved.blocks()) {
            ObjectNode n = arr.addObject();
            n.put("key", b.key());
            n.put("start", b.start().toString());
            n.put("end", b.end().toString());
            n.put("kind", b.kind());
            if (b.label() != null) n.put("label", b.label());
            if (b.client() != null) n.put("client", b.client());
        }
        ArrayNode removed = root.putArray("removed");
        saved.removed().forEach(removed::add);
        return root.toString();
    }

    static Saved parse(String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            List<Block> blocks = new ArrayList<>();
            for (JsonNode n : root.path("blocks")) {
                blocks.add(new Block(n.get("key").asText(), Instant.parse(n.get("start").asText()),
                        Instant.parse(n.get("end").asText()), n.path("kind").asText(CUSTOM),
                        n.hasNonNull("label") ? n.get("label").asText() : null,
                        n.hasNonNull("client") ? n.get("client").asText() : null));
            }
            List<String> removed = new ArrayList<>();
            root.path("removed").forEach(r -> removed.add(r.asText()));
            blocks.sort(Comparator.comparing(Block::start));
            return new Saved(blocks, removed);
        } catch (Exception e) {
            throw new IllegalStateException("Unreadable time blocks", e);
        }
    }
}
