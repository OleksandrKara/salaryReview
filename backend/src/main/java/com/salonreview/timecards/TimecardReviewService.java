package com.salonreview.timecards;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.salonreview.domain.SquareConnection;
import com.salonreview.repo.SquareConnectionRepository;
import com.salonreview.square.SquareLaborClient;
import com.salonreview.timecards.TimecardDayService.DayCalc;
import com.salonreview.timecards.TimecardDtos.*;
import com.salonreview.timecards.TimecardTypes.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Worker confirmation, approver sign-off, Square write and the audit trail. */
@Service
public class TimecardReviewService {

    private static final Logger log = LoggerFactory.getLogger(TimecardReviewService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final String UNPAID_BREAK = "Unpaid break";
    static final String PAID_REST = "Paid rest 10 min";

    private final JdbcTemplate jdbc;
    private final TimecardDayService days;
    private final SquareLaborClient labor;
    private final SquareConnectionRepository connections;
    private final TimecardSyncService sync;

    public TimecardReviewService(JdbcTemplate jdbc, TimecardDayService days, SquareLaborClient labor,
                                 SquareConnectionRepository connections, TimecardSyncService sync) {
        this.jdbc = jdbc;
        this.days = days;
        this.labor = labor;
        this.connections = connections;
        this.sync = sync;
    }

    // ---- worker ----

    /** Keeps the worker's times without confirming the day. Any change puts the day back to unconfirmed. */
    public DayView saveBlocks(Long businessId, Long providerId, BlocksRequest req) {
        requireW2(businessId, providerId);
        LocalDate date = workDate(req.date());
        DayCalc c = days.calc(businessId, providerId, date);
        requireEditable(c);
        storeBlocks(businessId, providerId, date, c, requestedBlocks(businessId, c, date, req.blocks(), req.removed()));
        return days.view(businessId, providerId, date, false);
    }

    public DayView submit(Long businessId, Long providerId, SubmitRequest req) {
        requireW2(businessId, providerId);
        LocalDate date = workDate(req.date());
        DayCalc c = days.calc(businessId, providerId, date);
        if (req.blocks() != null) return submitBlocks(businessId, providerId, date, c, req);
        List<DayTimecard> cards = c.timecards();
        if (c.source().equals("NONE") || c.source().equals("VOIDED")) {
            if (req.start() == null || req.end() == null) throw bad("No work recorded for this day");
            if (req.note() == null || req.note().isBlank()) throw bad("A note is required for a manually added shift");
            cards = List.of(new DayTimecard(new TimeSpan(Instant.parse(req.start()), Instant.parse(req.end())), List.of()));
        }
        requireEditable(c);
        requireDayOver(c, date);
        if (c.source().equals("SQUARE") && (req.start() != null || req.end() != null)) {
            TimeSpan sq = cards.get(0).span();
            boolean same = (req.start() == null || Instant.parse(req.start()).equals(sq.start()))
                    && (req.end() == null || Instant.parse(req.end()).equals(sq.end()));
            if (!same) throw bad("These hours come from Square. Ask your manager to adjust them");
        }

        String mode = c.source().equals("SQUARE") ? "EXTERNAL" : "DRAFT";
        String proposed = null;
        if (mode.equals("DRAFT")) {
            cards = applyEdits(cards, req);
            proposed = TimecardDayService.proposedJson(cards);
        }
        return confirm(businessId, providerId, date, c, req, mode, cards, proposed, null);
    }

    /** Times first, break questions second: without answers only the times are saved and the questions returned. */
    private DayView submitBlocks(Long businessId, Long providerId, LocalDate date, DayCalc c, SubmitRequest req) {
        requireEditable(c);
        requireDayOver(c, date);
        TimecardBlocks.Saved saved = requestedBlocks(businessId, c, date, req.blocks(), req.removed());
        if (saved.blocks().isEmpty() && (req.note() == null || req.note().isBlank())) {
            throw bad("Add a note to say why there were no hours this day");
        }
        if ((c.source().equals("NONE") || c.source().equals("VOIDED"))
                && (req.note() == null || req.note().isBlank())) {
            throw bad("A note is required for a manually added shift");
        }
        storeBlocks(businessId, providerId, date, c, saved);
        List<DayTimecard> cards = TimecardBlocks.toCards(saved.blocks());
        return confirm(businessId, providerId, date, c, req, "DRAFT", cards, TimecardDayService.proposedJson(cards),
                TimecardBlocks.json(saved));
    }

    private DayView confirm(Long businessId, Long providerId, LocalDate date, DayCalc c, SubmitRequest req,
                            String mode, List<DayTimecard> cards, String proposed, String blocksJson) {
        // The box is only offered on days up to 6 hours. If the day grew after it was ticked, the waiver is simply not
        // used (the meal questions come back) instead of refusing the whole confirmation.
        boolean waiver = Boolean.TRUE.equals(req.mealWaiver())
                && (cards.isEmpty() || days.paidMinutesOf(cards, date, c.rateCents()) <= TimecardDayService.RULES.mealWaiverMaxMinutes());
        if (waiver && !days.activeWaiver(businessId, providerId)) throw bad("Sign the meal waiver first");
        boolean waiverEff = waiver || days.waiverAppliesOn(businessId, providerId, date);
        // Square days confirmed under the earlier rules keep them; everything else is judged by the pauses.
        boolean usesBlocks = req.blocks() != null || c.review() == null || c.review().usesBlocks();
        List<AnswerDto> answers = req.answers() == null ? List.of() : req.answers();
        boolean manualShift = req.blocks() == null && (c.source().equals("NONE") || c.source().equals("VOIDED"));
        if (usesBlocks && c.source().equals("SQUARE")) {
            // Questions are read from the timecard itself, not from breaks added by earlier answers.
            cards = days.mirrorCards(businessId, providerId, date).isEmpty() ? cards
                    : days.mirrorCards(businessId, providerId, date);
        }
        List<BreakQuestionDto> questions;
        if (usesBlocks) {
            questions = days.questionsFor(providerId, cards, date, c.rateCents(), waiverEff, null);
        } else {
            boolean generated = c.generatedBreaks() && mode.equals("DRAFT");
            long paid0 = days.paidMinutesOf(cards, date, c.rateCents());
            questions = days.breakQuestions(cards,
                    days.analyze(providerId, cards, date, c.rateCents(), generated, waiverEff), paid0, generated, waiverEff);
        }
        // Step two has not happened yet: hand the questions back instead of failing.
        if (req.blocks() != null && !questions.isEmpty() && answers.isEmpty()) {
            if (req.note() != null) {
                jdbc.update("UPDATE timecard_review SET note = ? WHERE business_id = ? AND provider_id = ? AND work_date = ?",
                        req.note(), businessId, providerId, java.sql.Date.valueOf(date));
            }
            return days.view(businessId, providerId, date, false);
        }
        String confirmedJson = null;
        String answersJson = null;
        boolean restAttested = false;
        if (!questions.isEmpty() && !(manualShift && answers.isEmpty())) {
            List<AnswerDto> kept = new ArrayList<>();
            List<TimecardBreak> asked = new ArrayList<>();
            java.util.Set<String> askedKinds = new java.util.HashSet<>();
            for (BreakQuestionDto q : questions) {
                askedKinds.add(q.kind());
                AnswerDto a = answers.stream().filter(x -> q.kind().equals(x.kind()) && q.index() == x.index())
                        .findFirst().orElseThrow(() -> bad("Answer the break questions"));
                kept.add(resolveAnswer(q, a, asked));
            }
            Instant lo = cards.stream().map(x -> x.span().start()).min(Comparator.naturalOrder()).orElseThrow();
            Instant hi = cards.stream().map(x -> x.span().end()).max(Comparator.naturalOrder()).orElseThrow();
            List<TimecardBreak> seen = new ArrayList<>();
            for (DayTimecard card : cards) {
                for (TimecardBreak b : card.breaks()) {
                    String k = b.kind() == BreakKind.UNPAID ? "MEAL" : "REST";
                    // Pauses seen in the times are facts and stay, whatever was asked about the rest of the day.
                    if (usesBlocks || !askedKinds.contains(k)) seen.add(b);
                }
            }
            // What the worker declared wins over an overlapping pause seen in the times (a longer lunch than the calendar gap).
            List<TimecardBreak> all = BreakMerge.apply(seen, asked);
            validateBreaks(all, lo, hi);
            List<AnswerDto> restAnswers = kept.stream().filter(x -> "REST".equals(x.kind())).toList();
            restAttested = !restAnswers.isEmpty() && restAnswers.stream().allMatch(x -> "YES".equals(x.answer()))
                    && restAnswers.stream().anyMatch(x -> x.start() == null);
            confirmedJson = TimecardDayService.confirmedBreaksJson(all);
            answersJson = TimecardDayService.answersJson(kept);
            cards = TimecardDayService.applyConfirmed(cards, confirmedJson);
            if (mode.equals("DRAFT")) proposed = TimecardDayService.proposedJson(cards);
            if (!usesBlocks) {
                DayAnalysis after = days.analyze(providerId, cards, date, c.rateCents(), false, waiverEff);
                List<BreakQuestionDto> residual = days.breakQuestions(cards, after,
                        days.paidMinutesOf(cards, date, c.rateCents()), false, waiverEff);
                for (BreakQuestionDto q : residual) {
                    boolean covered = kept.stream().anyMatch(x -> q.kind().equals(x.kind()) && q.index() == x.index());
                    if (!covered) throw bad("Answer the break questions");
                }
            }
        }
        long paid = cards.isEmpty() ? 0 : days.paidMinutesOf(cards, date, c.rateCents());
        if (waiver && paid > TimecardDayService.RULES.mealWaiverMaxMinutes()) {
            throw bad("A meal waiver is only allowed on days up to 6 hours");
        }
        boolean rests = (!usesBlocks && Boolean.TRUE.equals(req.restsTaken())) || restAttested;
        long id = ensureReview(businessId, providerId, date, mode);
        String before = snapshot(id);
        jdbc.update("UPDATE timecard_review SET mode = ?, status = 'WORKER_CONFIRMED', proposed_json = ?, meal_waiver = ?, "
                        + "rest_confirmed = ?, note = ?, worker_confirmed_at = now() WHERE id = ? AND business_id = ?",
                mode, proposed, waiver, rests, req.note(), id, businessId);
        if (usesBlocks) {
            // A Square day gets its blocks recorded too, so it keeps being judged by its pauses after confirmation.
            String blocks = blocksJson == null && c.source().equals("SQUARE")
                    ? TimecardBlocks.json(new TimecardBlocks.Saved(c.blocks(), List.of())) : blocksJson;
            ObviousBreaks.Rests plan = cards.isEmpty() ? null : ObviousBreaks.plan(cards,
                    paid, TimecardDayService.answeredSpans(answersJson), TimecardDayService.RULES,
                    ObviousBreaks.mealSeparate(date), waiverEff);
            jdbc.update("UPDATE timecard_review SET confirmed_breaks_json = ?, break_answers_json = ?, "
                            + "break_obvious_json = ?, blocks_json = COALESCE(?, blocks_json) WHERE id = ? AND business_id = ?",
                    confirmedJson, answersJson, obviousJson(plan, questions.size()), blocks, id, businessId);
        } else if (confirmedJson != null) {
            jdbc.update("UPDATE timecard_review SET confirmed_breaks_json = ?, break_answers_json = ? "
                    + "WHERE id = ? AND business_id = ?", confirmedJson, answersJson, id, businessId);
        }
        audit(businessId, id, "provider:" + providerId, "WORKER_CONFIRM", before, snapshot(id));
        return days.view(businessId, providerId, date, false);
    }

    /** What the audit trail keeps about breaks nobody had to be asked about. */
    static String obviousJson(ObviousBreaks.Rests plan, int questionsAsked) {
        if (plan == null) return null;
        ObjectNode root = MAPPER.createObjectNode();
        root.put("questionsAsked", questionsAsked);
        if (plan.mealPause() != null) putSpan(root.putObject("mealPause"), plan.mealPause());
        root.put("restsRequired", plan.restsRequired());
        root.put("restsCoveredByPauses", plan.restsCovered());
        ArrayNode pauses = root.putArray("restPauses");
        plan.restPauses().forEach(p -> putSpan(pauses.addObject(), p));
        return root.toString();
    }

    private static void putSpan(ObjectNode n, TimeSpan s) {
        n.put("start", s.start().toString());
        n.put("end", s.end().toString());
    }

    private LocalDate workDate(String value) {
        LocalDate date = parseDate(value);
        if (date.isAfter(LocalDate.now(TimecardDayService.RULES.zone()))) throw bad("Cannot confirm a future day");
        return date;
    }

    private static void requireEditable(DayCalc c) {
        if ("APPROVED".equals(c.status()) || "CONFIRMED_PENDING_WRITE".equals(c.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "This day is already approved. Ask your manager to reopen it or to adjust the hours");
        }
    }

    /** Today can be confirmed only once the last appointment of the day has started. */
    private static void requireDayOver(DayCalc c, LocalDate date) {
        Instant now = Instant.now();
        if (!date.equals(LocalDate.ofInstant(now, TimecardDayService.RULES.zone()))) return;
        c.appointments().stream()
                .filter(a -> a.status() != AppointmentStatus.CANCELLED && a.span().start().isAfter(now))
                .findFirst().ifPresent(a -> {
                    throw bad("You still have an appointment at " + java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US)
                            .format(a.span().start().atZone(TimecardDayService.RULES.zone()))
                            + " today. Confirm the day after it");
                });
    }

    /** Validates what the client sent. Names of appointment blocks come from the server, never from the client. */
    private TimecardBlocks.Saved requestedBlocks(Long businessId, DayCalc c, LocalDate date, List<BlockInput> in,
                                                 List<String> removed) {
        if (c.source().equals("SQUARE")) throw bad("These hours come from Square. Ask your manager to adjust them");
        Instant now = Instant.now();
        boolean today = date.equals(LocalDate.ofInstant(now, TimecardDayService.RULES.zone()));
        // Times of today may not run past this moment.
        return buildBlocks(businessId, c, date, in, removed, today ? now : null,
                today ? now.plusSeconds(TimecardDayService.RULES.padMinutes() * 60L) : null);
    }

    private TimecardBlocks.Saved buildBlocks(Long businessId, DayCalc c, LocalDate date, List<BlockInput> in,
                                             List<String> removed, Instant latestStart, Instant latestEnd) {
        if (in == null) throw bad("Times are required");
        if (in.size() > TimecardBlocks.MAX_BLOCKS) throw bad("Too many time blocks");
        java.util.Map<String, TimecardBlocks.Block> known = new java.util.HashMap<>();
        c.draft().forEach(b -> known.put(b.key(), b));
        c.blocks().forEach(b -> known.put(b.key(), b));
        TimecardDayService.Labels labels = days.labels(businessId, c);
        List<TimecardBlocks.Block> blocks = new ArrayList<>();
        for (BlockInput b : in) {
            if (b.key() == null || b.key().isBlank() || b.key().length() > 100) throw bad("Invalid time block");
            Instant start;
            Instant end;
            try {
                start = Instant.parse(b.start());
                end = Instant.parse(b.end());
            } catch (RuntimeException e) {
                throw bad("Enter both the start and the end of every block");
            }
            if (!end.isAfter(start)) throw bad("End must be after start");
            TimecardBlocks.Block base = known.get(b.key());
            String label = base == null ? (b.label() == null || b.label().isBlank() ? null : b.label().trim()) : base.label();
            String client = base == null ? null : base.client();
            String[] named = labels == null ? null : labels.byKey().get(b.key());
            if (named != null) {
                label = named[0] != null ? named[0] : label;
                client = named[1] != null ? named[1] : client;
            }
            // Service names from Square can be long ("Russian Gel-Overlay Manicure . Nail Artist, Removal Gel, ..."): shorten, never refuse.
            if (label != null && label.length() > TimecardBlocks.MAX_LABEL) label = label.substring(0, TimecardBlocks.MAX_LABEL - 1).trim() + "\u2026";
            blocks.add(new TimecardBlocks.Block(b.key(), start, end,
                    base == null ? TimecardBlocks.CUSTOM : base.kind(), label, client));
        }
        blocks.sort(Comparator.comparing(TimecardBlocks.Block::start));
        String problem = TimecardBlocks.problem(blocks, date, TimecardDayService.RULES.zone(), latestStart, latestEnd);
        if (problem != null) throw bad(problem);
        java.util.Set<String> present = new java.util.HashSet<>();
        blocks.forEach(b -> present.add(b.key()));
        java.util.LinkedHashSet<String> gone = new java.util.LinkedHashSet<>();
        if (removed != null) removed.stream().filter(known::containsKey).forEach(gone::add);
        // An appointment block that was left out is a removed one, or it would come back on the next load.
        c.draft().forEach(d -> gone.add(d.key()));
        gone.removeAll(present);
        return new TimecardBlocks.Saved(blocks, new ArrayList<>(gone));
    }

    private void storeBlocks(Long businessId, Long providerId, LocalDate date, DayCalc c, TimecardBlocks.Saved saved) {
        boolean stored = c.review() != null && c.review().blocksJson() != null;
        TimecardBlocks.Saved current = stored ? TimecardBlocks.parse(c.review().blocksJson())
                : new TimecardBlocks.Saved(c.blocks(), List.of());
        if (TimecardBlocks.sameTimes(current, saved) && (stored || c.source().equals("DRAFT"))) {
            if (stored) return;
            // Unchanged pre-filled times: remember them, but the day's state stays as it is.
            if (c.review() != null && !"PROPOSED".equals(c.status())) return;
        }
        long id = ensureReview(businessId, providerId, date, "DRAFT");
        String before = snapshot(id);
        jdbc.update("UPDATE timecard_review SET mode = 'DRAFT', status = 'PROPOSED', blocks_json = ?, proposed_json = ?, "
                        + "confirmed_breaks_json = NULL, break_answers_json = NULL, break_obvious_json = NULL, "
                        + "meal_waiver = FALSE, rest_confirmed = FALSE, worker_confirmed_at = NULL, voided_at = NULL, "
                        + "voided_by = NULL, void_reason = NULL WHERE id = ? AND business_id = ?",
                TimecardBlocks.json(saved), TimecardDayService.proposedJson(TimecardBlocks.toCards(saved.blocks())),
                id, businessId);
        audit(businessId, id, "provider:" + providerId, "WORKER_TIMES", before, snapshot(id));
    }

    /** Turns one worker answer into the break it confirms (or none), enforcing the reason rule. */
    AnswerDto resolveAnswer(BreakQuestionDto q, AnswerDto a, List<TimecardBreak> out) {
        BreakKind kind = "MEAL".equals(q.kind()) ? BreakKind.UNPAID : BreakKind.PAID_REST;
        String reason = a.reason() == null || a.reason().isBlank() ? null : a.reason().trim();
        if (reason != null && reason.length() > 200) throw bad("Reason is too long");
        String answer = a.answer() == null ? "" : a.answer();
        switch (answer) {
            case "YES" -> {
                if (q.assumedStart() == null) {
                    // A rest needs no time of day: "I took it" stands as the record. A meal always needs its time.
                    if (kind == BreakKind.PAID_REST) return new AnswerDto(q.kind(), q.index(), "YES", null, null, null);
                    throw bad("There is no proposed break to confirm");
                }
                out.add(new TimecardBreak(new TimeSpan(Instant.parse(q.assumedStart()), Instant.parse(q.assumedEnd())), kind));
                return new AnswerDto(q.kind(), q.index(), "YES", q.assumedStart(), q.assumedEnd(), null);
            }
            case "DIFF" -> {
                if (a.start() == null || a.end() == null) throw bad("Enter when the break was");
                TimeSpan span;
                try {
                    span = new TimeSpan(Instant.parse(a.start()), Instant.parse(a.end()));
                } catch (java.time.format.DateTimeParseException e) {
                    throw bad("Invalid time");
                }
                if (!span.end().isAfter(span.start())) throw bad("Break end must be after its start");
                if (kind == BreakKind.UNPAID && span.minutes() < TimecardDayService.RULES.mealMinutes() && reason == null) {
                    throw bad("A meal under 30 minutes needs a short reason");
                }
                out.add(new TimecardBreak(span, kind));
                return new AnswerDto(q.kind(), q.index(), "DIFF", a.start(), a.end(), reason);
            }
            case "NO" -> {
                if (reason == null) throw bad("Give a short reason for the missed break");
                return new AnswerDto(q.kind(), q.index(), "NO", null, null, reason);
            }
            default -> throw bad("Answer the break questions");
        }
    }

    List<DayTimecard> applyEdits(List<DayTimecard> cards, SubmitRequest req) {
        if (cards.isEmpty()) return cards;
        DayTimecard first = cards.get(0);
        Instant start = req.start() == null ? first.span().start() : Instant.parse(req.start());
        Instant end = req.end() == null ? first.span().end() : Instant.parse(req.end());
        if (!end.isAfter(start)) throw bad("End must be after start");
        if (java.time.Duration.between(start, end).toHours() > 16) throw bad("A day cannot be longer than 16 hours");
        TimeSpan span = new TimeSpan(start, end);
        List<TimecardBreak> breaks = new ArrayList<>();
        for (TimecardBreak b : first.breaks()) {
            if (!b.span().start().isBefore(start) && !b.span().end().isAfter(end)) breaks.add(b);
        }
        if (req.mealStart() != null && req.mealEnd() != null) {
            Instant ms = Instant.parse(req.mealStart());
            Instant me = Instant.parse(req.mealEnd());
            if (!me.isAfter(ms) || ms.isBefore(start) || me.isAfter(end)) throw bad("Meal must be inside the work day");
            TimeSpan meal = new TimeSpan(ms, me);
            breaks.removeIf(b -> b.kind() == BreakKind.UNPAID && b.span().overlaps(meal));
            breaks.add(new TimecardBreak(meal, BreakKind.UNPAID));
        }
        breaks.sort(Comparator.comparing(b -> b.span().start()));
        return List.of(new DayTimecard(span, breaks));
    }

    /** Worker cancels a shift they added by hand (no appointments behind it) that is not approved yet. */
    public DayView withdraw(Long businessId, Long providerId, String dateStr, String reason) {
        requireW2(businessId, providerId);
        LocalDate date = parseDate(dateStr);
        DayCalc c = days.calc(businessId, providerId, date);
        if (c.source().equals("SQUARE")) throw bad("This shift is already in Square. Ask your manager to remove it");
        if (!c.source().equals("DRAFT") || !c.appointments().isEmpty()) {
            throw bad("Only a shift you added by hand can be cancelled. Ask your manager for other days");
        }
        if ("APPROVED".equals(c.status())) throw new ResponseStatusException(HttpStatus.CONFLICT, "Day already approved");
        voidReview(businessId, providerId, date, "provider:" + providerId, reason, "WORKER_VOID");
        return days.view(businessId, providerId, date, false);
    }

    // ---- approver ----

    /** Approver cancels a day that has no Square timecard: it leaves payroll and reminders but stays in the audit trail. */
    public DayView voidDay(Long businessId, Long userId, String role, Long providerId, LocalDate date, String reason) {
        requireW2(businessId, providerId);
        requireApprover(businessId, userId, role, providerId);
        DayCalc c = days.calc(businessId, providerId, date);
        if (c.source().equals("SQUARE")) throw bad("This shift is a Square timecard. Delete it in Square and it disappears here");
        if (c.source().equals("NONE") || c.source().equals("VOIDED")) throw bad("Nothing to cancel on this day");
        voidReview(businessId, providerId, date, "user:" + userId, reason, "VOID");
        return days.view(businessId, providerId, date, "OWNER".equals(role));
    }

    public DayView restoreDay(Long businessId, Long userId, String role, Long providerId, LocalDate date) {
        requireApprover(businessId, userId, role, providerId);
        DayCalc c = days.calc(businessId, providerId, date);
        if (!"VOIDED".equals(c.status())) throw bad("This day is not cancelled");
        long id = ensureReview(businessId, providerId, date, "DRAFT");
        String before = snapshot(id);
        jdbc.update("UPDATE timecard_review SET status = 'NEEDS_REVIEW', voided_at = NULL, voided_by = NULL, "
                + "void_reason = NULL WHERE id = ? AND business_id = ?", id, businessId);
        audit(businessId, id, "user:" + userId, "RESTORE", before, snapshot(id));
        return days.view(businessId, providerId, date, "OWNER".equals(role));
    }

    private void voidReview(Long businessId, Long providerId, LocalDate date, String actor, String reason, String action) {
        if (reason == null || reason.isBlank()) throw bad("Give a short reason");
        if (reason.length() > 300) throw bad("Reason is too long");
        long id = ensureReview(businessId, providerId, date, "DRAFT");
        String before = snapshot(id);
        jdbc.update("UPDATE timecard_review SET status = 'VOIDED', voided_at = now(), voided_by = ?, void_reason = ? "
                + "WHERE id = ? AND business_id = ?", actor, reason.trim(), id, businessId);
        audit(businessId, id, actor, action, before, snapshot(id));
    }

    public DayView approve(Long businessId, Long userId, String role, Long providerId, LocalDate date, boolean onBehalf) {
        requireW2(businessId, providerId);
        requireApprover(businessId, userId, role, providerId);
        DayCalc c = days.calc(businessId, providerId, date);
        if (c.source().equals("NONE")) throw bad("No work recorded for this day");
        if (c.rateCents() == null) throw bad("No hourly rate set for this day");
        if (c.source().equals("DRAFT") && c.timecards().isEmpty()) {
            throw bad("There are no hours on this day. Cancel the shift instead");
        }
        String status = c.status();
        if (c.source().equals("DRAFT") && !"WORKER_CONFIRMED".equals(status) && !"CONFIRMED_PENDING_WRITE".equals(status)
                && !onBehalf) {
            throw bad("The worker has not confirmed this day yet");
        }
        long id = ensureReview(businessId, providerId, date, c.source().equals("SQUARE") ? "EXTERNAL" : "DRAFT");
        String before = snapshot(id);
        String squareId = null;
        Integer version = null;
        boolean writeFailed = false;
        if (c.source().equals("DRAFT")) {
            try {
                JsonNode created = writeToSquare(businessId, providerId, c);
                squareId = created.path("id").asText(null);
                version = created.hasNonNull("version") ? created.get("version").asInt() : null;
                sync.upsert(businessId, providerId, created);
            } catch (RuntimeException e) {
                log.warn("Square timecard write failed for provider {} on {}: {}", providerId, date, e.toString());
                writeFailed = true;
            }
        } else {
            if (c.review() != null && c.review().confirmedBreaksJson() != null && c.timecards().size() == 1
                    && breaksDiffer(days.mirrorCards(businessId, providerId, date), c.timecards())) {
                DayTimecard card = c.timecards().get(0);
                try {
                    updateSquareTimecard(businessId, providerId, date, c, card.span().start(), card.span().end(), card.breaks());
                } catch (RuntimeException e) {
                    log.warn("Square break write-back failed for provider {} on {}: {}", providerId, date, e.toString());
                    writeFailed = true;
                }
            }
            List<Object[]> v = jdbc.query("SELECT square_timecard_id, square_version FROM square_timecard_mirror "
                            + "WHERE business_id = ? AND provider_id = ? AND work_date = ? AND NOT deleted ORDER BY start_at",
                    (rs, i) -> new Object[] {rs.getString(1), rs.getInt(2)},
                    businessId, providerId, java.sql.Date.valueOf(date));
            if (!v.isEmpty()) {
                squareId = (String) v.get(0)[0];
                version = v.stream().mapToInt(o -> (Integer) o[1]).max().orElse(0);
            }
        }
        // A day approved while its pauses count as breaks keeps being judged that way.
        if (c.rests() != null) {
            jdbc.update("UPDATE timecard_review SET blocks_json = COALESCE(blocks_json, ?) WHERE id = ? AND business_id = ?",
                    TimecardBlocks.json(new TimecardBlocks.Saved(c.blocks(), List.of())), id, businessId);
        }
        if (writeFailed) {
            jdbc.update("UPDATE timecard_review SET status = 'CONFIRMED_PENDING_WRITE', approved_by_user_id = ?, approved_at = now() "
                    + "WHERE id = ? AND business_id = ?", userId, id, businessId);
        } else {
            jdbc.update("UPDATE timecard_review SET status = 'APPROVED', approved_by_user_id = ?, approved_at = now(), "
                            + "square_timecard_id = ?, square_version = ? WHERE id = ? AND business_id = ?",
                    userId, squareId, version, id, businessId);
        }
        audit(businessId, id, "user:" + userId, onBehalf ? "APPROVE_ON_BEHALF" : "APPROVE", before, snapshot(id));
        return days.view(businessId, providerId, date, "OWNER".equals(role));
    }

    /**
     * Approver corrects the start/end of a day. A Square day is changed in Square itself (the timecard is the
     * source of truth for pay) and mirrored back; a draft day just changes its proposed hours. The day returns
     * to NEEDS_REVIEW so the approver checks the findings and approves again.
     */
    public DayView adjust(Long businessId, Long userId, String role, Long providerId, LocalDate date,
                          String startIso, String endIso, String note) {
        return adjust(businessId, userId, role, providerId, date, startIso, endIso, note, null);
    }

    /**
     * The approver's correction in the block format: the day runs from the first block to the last, the pauses
     * between blocks are its unpaid breaks, and {@code rests} are the paid rests actually taken inside them.
     */
    public DayView adjustBlocks(Long businessId, Long userId, String role, Long providerId, LocalDate date,
                                List<BlockInput> in, List<TimecardBreak> rests, String note) {
        requireW2(businessId, providerId);
        requireApprover(businessId, userId, role, providerId);
        if (in == null || in.isEmpty()) throw bad("Keep at least one block, or cancel the shift");
        DayCalc c = days.calc(businessId, providerId, date);
        TimecardBlocks.Saved saved = buildBlocks(businessId, c, date, in, null, null, null);
        DayTimecard card = TimecardBlocks.toCards(saved.blocks()).get(0);
        List<TimecardBreak> breaks = new ArrayList<>(card.breaks());
        if (rests != null) rests.stream().filter(b -> b.kind() == BreakKind.PAID_REST).forEach(breaks::add);
        DayView view = adjust(businessId, userId, role, providerId, date, card.span().start().toString(),
                card.span().end().toString(), note, breaks);
        long id = ensureReview(businessId, providerId, date, "DRAFT");
        String before = snapshot(id);
        jdbc.update("UPDATE timecard_review SET blocks_json = ? WHERE id = ? AND business_id = ?",
                TimecardBlocks.json(saved), id, businessId);
        audit(businessId, id, "user:" + userId, "ADJUST_BLOCKS", before, snapshot(id));
        return days.view(businessId, providerId, date, "OWNER".equals(role));
    }

    /** breaksEdit, when not null, replaces every break of the day: meals (UNPAID) and rests (PAID_REST). */
    public DayView adjust(Long businessId, Long userId, String role, Long providerId, LocalDate date,
                          String startIso, String endIso, String note, List<TimecardBreak> breaksEdit) {
        requireW2(businessId, providerId);
        requireApprover(businessId, userId, role, providerId);
        if (date.isAfter(LocalDate.now(TimecardDayService.RULES.zone()))) throw bad("Cannot change a future day");
        if (note == null || note.isBlank()) throw bad("A short reason is required");
        if (note.length() > 300) throw bad("Reason is too long");
        if (startIso == null || endIso == null) throw bad("Start and end are required");
        Instant start;
        Instant end;
        try {
            start = Instant.parse(startIso);
            end = Instant.parse(endIso);
        } catch (java.time.format.DateTimeParseException e) {
            throw bad("Invalid time");
        }
        if (!end.isAfter(start)) throw bad("End must be after start");
        if (java.time.Duration.between(start, end).toHours() > 16) throw bad("A day cannot be longer than 16 hours");
        if (!start.atZone(TimecardDayService.RULES.zone()).toLocalDate().equals(date)) {
            throw bad("Start must be on the selected day");
        }
        if (breaksEdit != null) validateBreaks(breaksEdit, start, end);
        DayCalc c = days.calc(businessId, providerId, date);
        if (c.source().equals("NONE") || c.source().equals("VOIDED")) throw bad("There is no shift to adjust on this day");
        long id = ensureReview(businessId, providerId, date, c.source().equals("SQUARE") ? "EXTERNAL" : "DRAFT");
        String before = snapshot(id);
        if (c.source().equals("SQUARE")) {
            updateSquareTimecard(businessId, providerId, date, c, start, end, breaksEdit);
        } else {
            List<DayTimecard> cards;
            if (breaksEdit != null) {
                List<TimecardBreak> sorted = new ArrayList<>(breaksEdit);
                sorted.sort(Comparator.comparing(x -> x.span().start()));
                cards = List.of(new DayTimecard(new TimeSpan(start, end), sorted));
            } else {
                cards = applyEdits(c.timecards(), new SubmitRequest(date.toString(), start.toString(),
                        end.toString(), null, null, null, null, null, null));
            }
            jdbc.update("UPDATE timecard_review SET proposed_json = ? WHERE id = ? AND business_id = ?",
                    TimecardDayService.proposedJson(cards), id, businessId);
        }
        jdbc.update("UPDATE timecard_review SET status = 'NEEDS_REVIEW', approved_at = NULL, approved_by_user_id = NULL, "
                + "note = ? WHERE id = ? AND business_id = ?", note.trim(), id, businessId);
        if (breaksEdit != null) {
            jdbc.update("UPDATE timecard_review SET confirmed_breaks_json = NULL WHERE id = ? AND business_id = ?", id, businessId);
        }
        // The stored blocks describe the old hours now; adjustBlocks writes the new ones after this.
        jdbc.update("UPDATE timecard_review SET blocks_json = NULL, break_obvious_json = NULL WHERE id = ? AND business_id = ?",
                id, businessId);
        audit(businessId, id, "user:" + userId, "ADJUST", before, snapshot(id));
        return days.view(businessId, providerId, date, "OWNER".equals(role));
    }

    private static boolean breaksDiffer(List<DayTimecard> mirror, List<DayTimecard> confirmed) {
        java.util.function.Function<List<DayTimecard>, java.util.Set<String>> keys = cards -> {
            java.util.Set<String> k = new java.util.TreeSet<>();
            for (DayTimecard card : cards) {
                for (TimecardBreak b : card.breaks()) k.add(b.span().start() + "|" + b.span().end() + "|" + b.kind());
            }
            return k;
        };
        return !keys.apply(mirror).equals(keys.apply(confirmed));
    }

    private void updateSquareTimecard(Long businessId, Long providerId, LocalDate date, DayCalc c, Instant start,
                                      Instant end, List<TimecardBreak> breaksEdit) {
        if (c.timecards().size() != 1) throw bad("This day has several Square timecards. Change it in Square");
        List<Object[]> rows = jdbc.query("SELECT square_timecard_id, square_version, breaks_json, timezone, "
                        + "hourly_rate_cents FROM square_timecard_mirror WHERE business_id = ? AND provider_id = ? "
                        + "AND work_date = ? AND NOT deleted",
                (rs, i) -> new Object[] {rs.getString(1), rs.getObject(2), rs.getString(3), rs.getString(4), rs.getObject(5)},
                businessId, providerId, java.sql.Date.valueOf(date));
        if (rows.size() != 1 || rows.get(0)[1] == null) throw bad("Square timecard is not synced yet. Try again in a minute");
        Object[] row = rows.get(0);
        SquareConnection conn = connections.findByBusinessId(businessId)
                .orElseThrow(() -> bad("Square is not connected"));
        List<String> members = days.memberIds(providerId);
        if (members.isEmpty()) throw bad("Provider is not linked to a Square team member");
        ObjectNode tc = MAPPER.createObjectNode();
        tc.put("location_id", conn.getLocationId());
        tc.put("team_member_id", members.get(0));
        tc.put("start_at", start.toString());
        tc.put("end_at", end.toString());
        tc.put("timezone", (String) row[3]);
        tc.put("version", ((Number) row[1]).intValue());
        if (row[4] != null) {
            ObjectNode wage = tc.putObject("wage");
            wage.put("title", "Nail technician");
            ObjectNode rate = wage.putObject("hourly_rate");
            rate.put("amount", ((Number) row[4]).intValue());
            rate.put("currency", "USD");
        }
        try {
            JsonNode breaks = MAPPER.readTree((String) row[2]);
            if (breaksEdit != null) {
                ArrayNode kept = MAPPER.createArrayNode();
                String unpaidType = null;
                String paidType = null;
                for (TimecardBreak u : breaksEdit) {
                    boolean paidRest = u.kind() == BreakKind.PAID_REST;
                    String typeId;
                    if (paidRest) {
                        if (paidType == null) paidType = breakTypeId(businessId, conn.getLocationId(), PAID_REST, 10, true);
                        typeId = paidType;
                    } else {
                        if (unpaidType == null) unpaidType = breakTypeId(businessId, conn.getLocationId(), UNPAID_BREAK, 30, false);
                        typeId = unpaidType;
                    }
                    ObjectNode bn = kept.addObject();
                    bn.put("start_at", u.span().start().toString());
                    bn.put("end_at", u.span().end().toString());
                    bn.put("break_type_id", typeId);
                    bn.put("name", paidRest ? PAID_REST : UNPAID_BREAK);
                    bn.put("expected_duration", "PT" + u.span().minutes() + "M");
                    bn.put("is_paid", paidRest);
                }
                breaks = kept;
            }
            tc.set("breaks", breaks);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw bad("Square timecard breaks could not be read");
        }
        JsonNode updated;
        try {
            updated = labor.updateTimecard(businessId, (String) row[0], tc);
        } catch (RuntimeException e) {
            log.warn("Square timecard update failed for provider {} on {}: {}", providerId, date, e.toString());
            throw bad("Square did not accept the change. Check that breaks fit inside the hours, or change it in Square");
        }
        sync.upsert(businessId, providerId, updated);
    }

    static void validateBreaks(List<TimecardBreak> breaks, Instant start, Instant end) {
        if (breaks.size() > 10) throw bad("Too many breaks");
        List<TimeSpan> sorted = breaks.stream().map(TimecardBreak::span).sorted(Comparator.comparing(TimeSpan::start)).toList();
        Instant prevEnd = null;
        for (TimeSpan b : sorted) {
            if (b.start().isBefore(start) || b.end().isAfter(end)) throw bad("Breaks must be inside the work day");
            if (prevEnd != null && b.start().isBefore(prevEnd)) throw bad("Breaks must not overlap");
            prevEnd = b.end();
        }
    }

    public DayView reopen(Long businessId, Long userId, String role, Long providerId, LocalDate date) {
        requireApprover(businessId, userId, role, providerId);
        long id = ensureReview(businessId, providerId, date, "DRAFT");
        String before = snapshot(id);
        jdbc.update("UPDATE timecard_review SET status = 'NEEDS_REVIEW' WHERE id = ? AND business_id = ?", id, businessId);
        audit(businessId, id, "user:" + userId, "REOPEN", before, snapshot(id));
        return days.view(businessId, providerId, date, "OWNER".equals(role));
    }

    /** Approver records that the required paid rests were not provided (premium owed) or clears it. */
    public DayView markRestNotProvided(Long businessId, Long userId, String role, Long providerId, LocalDate date,
                                       boolean notProvided) {
        requireApprover(businessId, userId, role, providerId);
        long id = ensureReview(businessId, providerId, date, "DRAFT");
        String before = snapshot(id);
        jdbc.update("UPDATE timecard_review SET rest_not_provided = ? WHERE id = ? AND business_id = ?",
                notProvided, id, businessId);
        audit(businessId, id, "user:" + userId, "REST_NOT_PROVIDED_" + notProvided, before, snapshot(id));
        return days.view(businessId, providerId, date, "OWNER".equals(role));
    }

    boolean canApprove(Long businessId, Long userId, String role, Long providerId) {
        if ("OWNER".equals(role)) return true;
        if (!"MANAGER".equals(role)) return false;
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM provider_time_approver WHERE business_id = ? "
                + "AND provider_id = ? AND app_user_id = ?", Integer.class, businessId, providerId, userId);
        return n != null && n > 0;
    }

    private void requireApprover(Long businessId, Long userId, String role, Long providerId) {
        if (!canApprove(businessId, userId, role, providerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not an approver for this worker");
        }
    }

    // ---- waiver ----

    public WaiverStatus waiver(Long businessId, Long providerId) {
        String name = employerName(businessId);
        List<WaiverStatus> r = jdbc.query("SELECT signed_at, signed_name, text_version, text_body FROM meal_waiver_agreement "
                        + "WHERE business_id = ? AND provider_id = ? AND revoked_at IS NULL ORDER BY signed_at DESC LIMIT 1",
                (rs, i) -> new WaiverStatus(true, rs.getTimestamp(1).toInstant().toString(), rs.getString(2),
                        rs.getString(3), rs.getString(4)),
                businessId, providerId);
        if (!r.isEmpty()) return r.get(0);
        return new WaiverStatus(false, null, null, MealWaiverText.VERSION, MealWaiverText.body(name));
    }

    public WaiverStatus signWaiver(Long businessId, Long providerId, String signedName, String ip) {
        requireW2(businessId, providerId);
        if (signedName == null || signedName.trim().length() < 3) throw bad("Type your full name to sign");
        if (waiver(businessId, providerId).signed()) return waiver(businessId, providerId);
        jdbc.update("INSERT INTO meal_waiver_agreement (business_id, provider_id, text_version, text_body, signed_name, "
                        + "signed_via, signed_ip) VALUES (?, ?, ?, ?, ?, 'WEB', ?)",
                businessId, providerId, MealWaiverText.VERSION, MealWaiverText.body(employerName(businessId)),
                signedName.trim(), ip);
        return waiver(businessId, providerId);
    }

    public WaiverStatus revokeWaiver(Long businessId, Long providerId, String note) {
        jdbc.update("UPDATE meal_waiver_agreement SET revoked_at = now(), revoked_note = ? WHERE business_id = ? "
                + "AND provider_id = ? AND revoked_at IS NULL", note, businessId, providerId);
        return waiver(businessId, providerId);
    }

    private String employerName(Long businessId) {
        List<String> n = jdbc.queryForList("SELECT name FROM business WHERE id = ?", String.class, businessId);
        return n.isEmpty() ? "the salon" : n.get(0);
    }

    // ---- Square write ----

    JsonNode writeToSquare(Long businessId, Long providerId, DayCalc c) {
        SquareConnection conn = connections.findByBusinessId(businessId)
                .orElseThrow(() -> bad("Square is not connected"));
        List<String> members = days.memberIds(providerId);
        if (members.isEmpty()) throw bad("Provider is not linked to a Square team member");
        String location = conn.getLocationId();
        String unpaidType = breakTypeId(businessId, location, UNPAID_BREAK, 30, false);
        DayTimecard card = c.timecards().get(0);
        ObjectNode tc = MAPPER.createObjectNode();
        tc.put("location_id", location);
        tc.put("team_member_id", members.get(0));
        tc.put("start_at", card.span().start().toString());
        tc.put("end_at", card.span().end().toString());
        tc.put("timezone", TimecardDayService.RULES.zone().getId());
        ObjectNode wage = tc.putObject("wage");
        wage.put("title", "Nail technician");
        ObjectNode rate = wage.putObject("hourly_rate");
        rate.put("amount", c.rateCents());
        rate.put("currency", "USD");
        ArrayNode bs = tc.putArray("breaks");
        for (TimecardBreak b : card.breaks()) {
            if (b.kind() != BreakKind.UNPAID) continue;
            ObjectNode bn = bs.addObject();
            bn.put("start_at", b.span().start().toString());
            bn.put("end_at", b.span().end().toString());
            bn.put("break_type_id", unpaidType);
            bn.put("name", UNPAID_BREAK);
            bn.put("expected_duration", "PT" + b.span().minutes() + "M");
            bn.put("is_paid", false);
        }
        return labor.createTimecard(businessId, tc);
    }

    private String breakTypeId(Long businessId, String location, String name, int minutes, boolean paid) {
        for (JsonNode bt : labor.listBreakTypes(businessId, location)) {
            if (name.equals(bt.path("break_name").asText())) return bt.path("id").asText();
        }
        return labor.createBreakType(businessId, location, name, minutes, paid).path("id").asText();
    }

    // ---- helpers ----

    private void requireW2(Long businessId, Long providerId) {
        List<String> t = jdbc.queryForList("SELECT worker_type FROM providers WHERE id = ? AND business_id = ?",
                String.class, providerId, businessId);
        if (t.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Provider not found");
        if (!WorkerTypes.tracksTime(t.get(0))) throw bad("This provider is not a W2 employee");
    }

    long ensureReview(Long businessId, Long providerId, LocalDate date, String mode) {
        jdbc.update("INSERT INTO timecard_review (business_id, provider_id, work_date, mode, status) "
                        + "VALUES (?, ?, ?, ?, 'PROPOSED') ON CONFLICT (business_id, provider_id, work_date) DO NOTHING",
                businessId, providerId, java.sql.Date.valueOf(date), mode);
        return jdbc.queryForObject("SELECT id FROM timecard_review WHERE business_id = ? AND provider_id = ? AND work_date = ?",
                Long.class, businessId, providerId, java.sql.Date.valueOf(date));
    }

    private String snapshot(long reviewId) {
        List<String> r = jdbc.queryForList("SELECT row_to_json(t)::text FROM (SELECT mode, status, proposed_json, meal_waiver, "
                + "rest_confirmed, rest_not_provided, note, square_timecard_id, square_version, void_reason, confirmed_breaks_json, break_answers_json, blocks_json, break_obvious_json FROM timecard_review "
                + "WHERE id = ?) t", String.class, reviewId);
        return r.isEmpty() ? null : r.get(0);
    }

    private void audit(Long businessId, long reviewId, String actor, String action, String before, String after) {
        RequestOrigin.Origin origin = RequestOrigin.current();
        jdbc.update("INSERT INTO timecard_audit (business_id, review_id, actor, action, before_json, after_json, actor_ip, actor_user_agent) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", businessId, reviewId, actor, action, before, after,
                origin.ip(), origin.userAgent());
    }

    static LocalDate parseDate(String s) {
        try {
            return LocalDate.parse(s);
        } catch (Exception e) {
            throw bad("Invalid date");
        }
    }

    static ResponseStatusException bad(String msg) {
        LoggerFactory.getLogger(TimecardReviewService.class).warn("Time card request rejected: {}", msg);
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
    }
}
