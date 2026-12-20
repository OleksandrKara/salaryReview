package com.salonreview.square;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.config.CurrentBusinessContext;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Free fixes and redos in one place, so managers can check that every one was captured and masters can see how they are counted.
 * A fix is a booking of the free "Fix (before 14 days)" service (see {@code fix_service_variation}). Whose work it fixes is read from
 * the note ("fix after Bayan") when it names someone, otherwise from the client's previous visit in the 15 days before. Full redos
 * come from the Redos page; booking notes that mention a redo but have no matching Redos entry are listed as candidates.
 */
@Service
public class QualityRegisterService {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE MMM d, h:mm a", Locale.US);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern AFTER = Pattern.compile("(?i)(?:after|from|после|от)\\s+([\\p{L}]+)");
    private static final Pattern REDO_WORD = Pattern.compile("(?i)(redo|re-do|переделк)");
    static final int SUMMARY_DAYS = 45;
    /** A free fix is at most an hour; more time than that is a redo. */
    static final int MAX_FIX_MINUTES = 60;
    /** Names people write in notes, mapped to the first name used in the system. */
    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("olesya", "lesya"), Map.entry("olesia", "lesya"), Map.entry("леся", "lesya"), Map.entry("олеся", "lesya"),
            Map.entry("лесе", "lesya"), Map.entry("лесей", "lesya"), Map.entry("байан", "bayan"), Map.entry("байана", "bayan"),
            Map.entry("таня", "tatiana"), Map.entry("татьяна", "tatiana"), Map.entry("яна", "yana"), Map.entry("яны", "yana"),
            Map.entry("сьюзан", "susan"), Map.entry("сьюзен", "susan"));

    private record Booking(String id, Instant start, String status, String customer, String note, String segments, String client) {}

    public record SummaryRow(Long providerId, String name, int bookings, int fixesOfOwnWork, double fixesPer100, int redos, int redoCandidates) {}

    public record FixRow(String bookingId, String when, String status, String fixer, int minutes, String timeSource, String originalMaster, String how,
                         String client, String note, boolean needsAttention) {}

    public record RedoNote(String bookingId, String when, String master, String originalMaster, String client, String note, boolean recorded) {}

    public record RedoRow(Long id, String originalMaster, String redoMaster, String originalDate, String redoDate, java.math.BigDecimal amount, String service) {}

    public record Register(int days, int summaryDays, List<SummaryRow> summary, List<FixRow> fixes, List<RedoNote> redoNotes, List<RedoRow> redos) {}

    private final JdbcTemplate jdbc;
    private final CurrentBusinessContext businessContext;

    public QualityRegisterService(JdbcTemplate jdbc, CurrentBusinessContext businessContext) {
        this.jdbc = jdbc;
        this.businessContext = businessContext;
    }

    public Register register(int days) {
        long businessId = businessContext.id();
        int window = Math.max(SUMMARY_DAYS, Math.min(days, 365));
        Instant now = Instant.now();
        Timestamp from = Timestamp.from(now.minusSeconds(window * 86400L));
        Timestamp summaryFrom = Timestamp.from(now.minusSeconds(SUMMARY_DAYS * 86400L));

        Map<String, Long> memberToProvider = new HashMap<>();
        Map<Long, String> names = new LinkedHashMap<>();
        jdbc.query("SELECT m.square_team_member_id, p.id, p.display_name FROM provider_square_member m JOIN providers p ON p.id = m.provider_id WHERE p.business_id = ?",
                rs -> {
                    memberToProvider.put(rs.getString(1), rs.getLong(2));
                    names.put(rs.getLong(2), rs.getString(3));
                }, businessId);
        Map<String, Long> firstName = new HashMap<>();
        for (Map.Entry<Long, String> e : names.entrySet()) firstName.putIfAbsent(e.getValue().split(" ")[0].toLowerCase(Locale.ROOT), e.getKey());
        Map<String, Long> variationAuthor = new HashMap<>();
        Set<String> fixVariations = new java.util.HashSet<>();
        jdbc.query("SELECT square_variation_id, provider_id FROM fix_service_variation WHERE business_id = ?", rs -> {
            fixVariations.add(rs.getString(1));
            long pid = rs.getLong(2);
            if (!rs.wasNull()) variationAuthor.put(rs.getString(1), pid);
        }, businessId);

        List<Booking> bookings = jdbc.query("SELECT b.square_booking_id, b.start_at, b.status, b.square_customer_id, b.seller_note, b.appointment_segments_json::text, "
                        + "trim(coalesce(c.given_name, '') || ' ' || coalesce(left(c.family_name, 1), '')) "
                        + "FROM square_booking b LEFT JOIN square_customer c ON c.business_id = b.business_id AND c.square_customer_id = b.square_customer_id "
                        + "WHERE b.business_id = ? AND b.start_at >= ?::timestamptz - interval '16 days' ORDER BY b.start_at",
                (rs, i) -> new Booking(rs.getString(1), rs.getTimestamp(2).toInstant(), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)),
                businessId, from);

        // Minutes the master reported in her confirmed time journal, per appointment (the block key is the booking id).
        Map<String, Integer> reported = new HashMap<>();
        jdbc.query("SELECT blocks_json FROM timecard_review WHERE business_id = ? AND status IN ('WORKER_CONFIRMED', 'APPROVED') AND blocks_json IS NOT NULL "
                + "AND work_date >= ?::date - 1", rs -> {
            try {
                for (JsonNode bl : JSON.readTree(rs.getString(1)).path("blocks")) {
                    if (!"APPT".equals(bl.path("kind").asText())) continue;
                    long mins = java.time.Duration.between(Instant.parse(bl.path("start").asText()), Instant.parse(bl.path("end").asText())).toMinutes();
                    reported.merge(bl.path("key").asText(), (int) mins, Integer::sum);
                }
            } catch (Exception e) {
                // an unreadable day is skipped: the booked time is used for it
            }
        }, businessId, from);
        List<FixRow> fixes = new ArrayList<>();
        List<RedoNote> notes = new ArrayList<>();
        Map<Long, Integer> mainCount = new HashMap<>(), fixCount = new HashMap<>(), noteCount = new HashMap<>();
        List<Object[]> redoRows = jdbc.query("SELECT r.id, r.original_provider_id, r.redo_provider_id, r.original_date, r.redo_date, r.amount, r.service_name "
                        + "FROM redo r JOIN providers p ON p.id = r.original_provider_id WHERE p.business_id = ? AND r.redo_date >= ?::date - 1 ORDER BY r.redo_date DESC",
                (rs, i) -> new Object[]{rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getDate(4).toLocalDate(), rs.getDate(5).toLocalDate(), rs.getBigDecimal(6), rs.getString(7)},
                businessId, from);

        for (int i = bookings.size() - 1; i >= 0; i--) {
            Booking b = bookings.get(i);
            if (b.start().isBefore(from.toInstant())) continue;
            List<JsonNode> segs = segments(b.segments());
            JsonNode fixSeg = null;
            for (JsonNode s : segs) if (fixVariations.contains(s.path("serviceVariationId").asText())) fixSeg = s;
            boolean inSummary = !b.start().isBefore(summaryFrom.toInstant());
            if (fixSeg != null) {
                Long fixerId = memberToProvider.get(fixSeg.path("teamMemberId").asText());
                String how;
                Long previous = previousMaster(bookings, i, memberToProvider, fixVariations);
                Long originalId = variationAuthor.get(fixSeg.path("serviceVariationId").asText());
                boolean attention;
                if (originalId != null) {
                    how = "service chosen";
                    // The chosen service and the client's last visit disagree: probably the wrong one was picked.
                    attention = previous != null && !previous.equals(originalId) && noteMaster(b.note(), firstName) == null;
                    if (attention) how = "service chosen, but the client's previous visit was with " + name(names, previous);
                } else {
                    originalId = noteMaster(b.note(), firstName);
                    if (originalId != null) how = "from the note";
                    else {
                        originalId = previous;
                        how = originalId == null ? "unknown" : "client's previous visit";
                    }
                    attention = originalId == null;
                }
                int bookedMinutes = 0;
                for (JsonNode sg : segs) if (fixVariations.contains(sg.path("serviceVariationId").asText())) bookedMinutes += sg.path("durationMinutes").asInt();
                // What the master reported decides; the booked time is only the manager's estimate until she does.
                Integer actual = reported.get(b.id());
                int fixMinutes = actual != null ? actual : bookedMinutes;
                String timeSource = actual != null ? "reported" : "estimate";
                if (fixMinutes > MAX_FIX_MINUTES) {
                    // More than an hour spent is a redo, whatever the service was called. The Redos page records it for the commission.
                    if ("ACCEPTED".equals(b.status())) {
                        LocalDate day = b.start().atZone(LA).toLocalDate();
                        final Long originalFinal = originalId;
                        boolean sameMaster = originalId != null && originalId.equals(fixerId);
                        boolean recorded = sameMaster || redoRows.stream().anyMatch(r -> (originalFinal == null || r[1].equals(originalFinal))
                                && Math.abs(java.time.temporal.ChronoUnit.DAYS.between((LocalDate) r[4], day)) <= 3);
                        notes.add(new RedoNote(b.id(), WHEN.format(b.start().atZone(LA)), name(names, fixerId), name(names, originalId), b.client(),
                                "Free Fix over 60 minutes (" + fixMinutes + " min, " + timeSource + ")" + (b.note() == null ? "" : ": " + clip(b.note())), recorded));
                        if (inSummary && !recorded && originalId != null) noteCount.merge(originalId, 1, Integer::sum);
                        if (originalId == null) {
                            fixes.add(new FixRow(b.id(), WHEN.format(b.start().atZone(LA)), b.status(), name(names, fixerId), fixMinutes, timeSource, "", how, b.client(), clip(b.note()), true));
                        }
                    }
                    continue;
                }
                if (b.note() != null && REDO_WORD.matcher(b.note()).find()) {
                    attention = true;
                    how = how + "; the note says redo: is it a redo?";
                }
                fixes.add(new FixRow(b.id(), WHEN.format(b.start().atZone(LA)), b.status(), name(names, fixerId), fixMinutes, timeSource,
                        originalId == null ? "" : name(names, originalId), how, b.client(), clip(b.note()), attention));
                if (inSummary && "ACCEPTED".equals(b.status()) && originalId != null) fixCount.merge(originalId, 1, Integer::sum);
                continue;
            }
            if (!"ACCEPTED".equals(b.status())) continue;
            if (inSummary) {
                for (Long pid : providersOf(segs, memberToProvider)) mainCount.merge(pid, 1, Integer::sum);
            }
            if (b.note() != null && REDO_WORD.matcher(b.note()).find()) {
                Long original = noteMaster(b.note(), firstName);
                Long doer = providersOf(segs, memberToProvider).stream().findFirst().orElse(null);
                LocalDate day = b.start().atZone(LA).toLocalDate();
                final Long originalFinal = original;
                boolean recorded = redoRows.stream().anyMatch(r -> (originalFinal == null || r[1].equals(originalFinal))
                        && Math.abs(java.time.temporal.ChronoUnit.DAYS.between((LocalDate) r[4], day)) <= 3);
                notes.add(new RedoNote(b.id(), WHEN.format(b.start().atZone(LA)), name(names, doer), name(names, original), b.client(), clip(b.note()), recorded));
                if (inSummary && !recorded && original != null) noteCount.merge(original, 1, Integer::sum);
            }
        }

        Map<Long, Integer> redoCount = new HashMap<>();
        List<RedoRow> redos = new ArrayList<>();
        for (Object[] r : redoRows) {
            redos.add(new RedoRow((Long) r[0], name(names, (Long) r[1]), name(names, (Long) r[2]), r[3].toString(), r[4].toString(), (java.math.BigDecimal) r[5], (String) r[6]));
            if (!((LocalDate) r[4]).isBefore(LocalDate.now(LA).minusDays(SUMMARY_DAYS))) redoCount.merge((Long) r[1], 1, Integer::sum);
        }
        List<SummaryRow> summary = new ArrayList<>();
        for (Map.Entry<Long, String> e : names.entrySet()) {
            int n = mainCount.getOrDefault(e.getKey(), 0), f = fixCount.getOrDefault(e.getKey(), 0);
            int r = redoCount.getOrDefault(e.getKey(), 0), c = noteCount.getOrDefault(e.getKey(), 0);
            if (n == 0 && f == 0 && r == 0 && c == 0) continue;
            summary.add(new SummaryRow(e.getKey(), e.getValue(), n, f, n == 0 ? 0 : Math.round(f * 1000.0 / n) / 10.0, r, c));
        }
        summary.sort((a, b) -> Integer.compare(b.bookings(), a.bookings()));
        return new Register(window, SUMMARY_DAYS, summary, fixes, notes, redos);
    }

    private static String name(Map<Long, String> names, Long id) {
        return id == null ? "" : names.getOrDefault(id, "#" + id);
    }

    private static String clip(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').trim();
        return t.length() > 90 ? t.substring(0, 90) : t;
    }

    private static List<JsonNode> segments(String json) {
        List<JsonNode> out = new ArrayList<>();
        try {
            if (json != null) JSON.readTree(json).forEach(out::add);
        } catch (Exception e) {
            // unreadable segments: the booking is skipped from the counts
        }
        return out;
    }

    private static List<Long> providersOf(List<JsonNode> segs, Map<String, Long> memberToProvider) {
        List<Long> out = new ArrayList<>();
        for (JsonNode s : segs) {
            Long id = memberToProvider.get(s.path("teamMemberId").asText());
            if (id != null && !out.contains(id)) out.add(id);
        }
        return out;
    }

    /** The master a note names after "after", "from", "после" or "от"; null when there is none or the name is unknown. */
    private static Long noteMaster(String note, Map<String, Long> firstName) {
        if (note == null) return null;
        Matcher m = AFTER.matcher(note);
        while (m.find()) {
            String w = m.group(1).toLowerCase(Locale.ROOT);
            w = ALIASES.getOrDefault(w, w);
            Long id = firstName.get(w);
            if (id != null) return id;
        }
        return null;
    }

    /** The master of the client's latest earlier non-fix visit in the 15 days before booking {@code index}, or null. */
    private static Long previousMaster(List<Booking> all, int index, Map<String, Long> memberToProvider, Set<String> fixVariations) {
        Booking b = all.get(index);
        if (b.customer() == null) return null;
        for (int j = index - 1; j >= 0; j--) {
            Booking p = all.get(j);
            if (p.start().isBefore(b.start().minusSeconds(15 * 86400L))) break;
            if (!b.customer().equals(p.customer()) || !"ACCEPTED".equals(p.status()) || !p.start().isBefore(b.start().minusSeconds(3600))) continue;
            List<JsonNode> segs = segments(p.segments());
            boolean isFix = segs.stream().anyMatch(s -> fixVariations.contains(s.path("serviceVariationId").asText()));
            if (isFix) continue;
            List<Long> who = providersOf(segs, memberToProvider);
            if (!who.isEmpty()) return who.get(0);
        }
        return null;
    }
}
