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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Free fixes and redos in one place. Both are bookings of the "Free Fix" service whose variation names the master whose work is fixed
 * (see {@code fix_service_variation}); the booking's team member is who does it. Up to 60 minutes (the master's reported time when
 * she has reported, otherwise the booked time) is a fix, more is a redo. Bookings of the old fix service, which has no author, fall back
 * to the client's previous visit. Redos recorded on the Redos page (they move the commission) are listed too.
 */
@Service
public class QualityRegisterService {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE MMM d, h:mm a", Locale.US);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int SUMMARY_DAYS = 45;
    /** A free fix is at most an hour; more time than that is a redo. */
    static final int MAX_FIX_MINUTES = 60;
    private record Booking(String id, Instant start, String status, String customer, String note, String segments, String client) {}

    public record SummaryRow(Long providerId, String name, int bookings, int fixesOfOwnWork, double fixesPer100, int redos, int redoCandidates) {}

    public record FixRow(String bookingId, String at, String when, String status, String fixer, int minutes, String timeSource, String originalMaster, String how,
                         String client, String note, boolean needsAttention) {}

    public record RedoNote(String bookingId, String at, String when, String master, String originalMaster, String client, String note, boolean recorded) {}

    public record RedoRow(Long id, String originalMaster, String redoMaster, String originalDate, String redoDate, java.math.BigDecimal amount, String service) {}

    /** A redo by another master, confirmed by her own reported time, that is not on the Redos page yet. */
    public record AutoRedo(String bookingId, String customerId, LocalDate redoDate, Long originalId, Long redoId, int minutes) {}

    public record Register(int days, int summaryDays, List<SummaryRow> summary, List<FixRow> fixes, List<RedoNote> redoNotes, List<RedoRow> redos,
                           List<AutoRedo> toRecord) {}

    private final JdbcTemplate jdbc;
    private final CurrentBusinessContext businessContext;

    public QualityRegisterService(JdbcTemplate jdbc, CurrentBusinessContext businessContext) {
        this.jdbc = jdbc;
        this.businessContext = businessContext;
    }

    public Register register(int days) {
        int window = Math.max(SUMMARY_DAYS, Math.min(days, 365));
        Instant now = Instant.now();
        return build(window, now.minusSeconds(window * 86400L), now.plusSeconds(86400), now.minusSeconds(SUMMARY_DAYS * 86400L), now.plusSeconds(86400),
                LocalDate.now(LA).minusDays(SUMMARY_DAYS), LocalDate.now(LA).plusDays(1));
    }

    /** A master's own month: what the counts and lists cover is exactly that calendar month (Los Angeles time). */
    public record MyItem(String when, String kind, String client, String otherMaster, int minutes) {}

    public record MyMonth(int year, int month, int bookings, int fixes, int redos, double fixesPer100, List<MyItem> items) {}

    public MyMonth myMonth(long providerId, int year, int month) {
        java.time.YearMonth ym = java.time.YearMonth.of(year, month);
        Instant from = ym.atDay(1).atStartOfDay(LA).toInstant(), to = ym.plusMonths(1).atDay(1).atStartOfDay(LA).toInstant();
        Register reg = build(31, from, to, from, to, ym.atDay(1), ym.plusMonths(1).atDay(1));
        String me = jdbc.queryForObject("SELECT display_name FROM providers WHERE id = ?", String.class, providerId);
        SummaryRow row = reg.summary().stream().filter(r -> r.providerId().equals(providerId)).findFirst().orElse(null);
        List<MyItem> items = new ArrayList<>();
        for (FixRow f : reg.fixes()) {
            if (me.equals(f.originalMaster()) && "ACCEPTED".equals(f.status())) items.add(new MyItem(f.at(), "FIX", f.client(), me.equals(f.fixer()) ? "" : f.fixer(), f.minutes()));
        }
        for (RedoNote n : reg.redoNotes()) {
            if (me.equals(n.originalMaster())) items.add(new MyItem(n.at(), "REDO", n.client(), me.equals(n.master()) ? "" : n.master(), 0));
        }
        for (RedoRow r : reg.redos()) {
            boolean seen = reg.redoNotes().stream().anyMatch(n -> me.equals(n.originalMaster()) && r.redoMaster().equals(n.master()));
            boolean inMonth = r.redoDate().compareTo(ym.atDay(1).toString()) >= 0 && r.redoDate().compareTo(ym.plusMonths(1).atDay(1).toString()) < 0;
            if (inMonth && me.equals(r.originalMaster()) && !seen) items.add(new MyItem(r.redoDate(), "REDO", "", r.redoMaster(), 0));
        }
        items.sort((a, b) -> b.when().compareTo(a.when()));
        return new MyMonth(year, month, row == null ? 0 : row.bookings(), row == null ? 0 : row.fixesOfOwnWork(),
                row == null ? 0 : row.redos() + row.redoCandidates(), row == null ? 0 : row.fixesPer100(), items);
    }

    /** One master over the last {@code days} days: her bookings, the fixes of her work and her redos. */
    public record WindowCounts(int bookings, int fixes, int redos) {}

    public WindowCounts windowCounts(long providerId, int days) {
        Instant now = Instant.now();
        Instant from = now.minusSeconds(days * 86400L);
        Register reg = build(days, from, now.plusSeconds(86400), from, now.plusSeconds(86400), LocalDate.now(LA).minusDays(days), LocalDate.now(LA).plusDays(1));
        SummaryRow row = reg.summary().stream().filter(r -> r.providerId().equals(providerId)).findFirst().orElse(null);
        return row == null ? new WindowCounts(0, 0, 0) : new WindowCounts(row.bookings(), row.fixesOfOwnWork(), row.redos() + row.redoCandidates());
    }

    private Register build(int window, Instant fromI, Instant toI, Instant summaryFromI, Instant summaryToI, LocalDate redoFrom, LocalDate redoTo) {
        long businessId = businessContext.id();
        Timestamp from = Timestamp.from(fromI);
        Timestamp summaryFrom = Timestamp.from(summaryFromI);

        Map<String, Long> memberToProvider = new HashMap<>();
        Map<Long, String> names = new LinkedHashMap<>();
        jdbc.query("SELECT m.square_team_member_id, p.id, p.display_name FROM provider_square_member m JOIN providers p ON p.id = m.provider_id WHERE p.business_id = ?",
                rs -> {
                    memberToProvider.put(rs.getString(1), rs.getLong(2));
                    names.put(rs.getLong(2), rs.getString(3));
                }, businessId);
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
        List<AutoRedo> toRecord = new ArrayList<>();
        Map<Long, Integer> mainCount = new HashMap<>(), fixCount = new HashMap<>(), noteCount = new HashMap<>();
        List<Object[]> redoRows = jdbc.query("SELECT r.id, r.original_provider_id, r.redo_provider_id, r.original_date, r.redo_date, r.amount, r.service_name "
                        + "FROM redo r JOIN providers p ON p.id = r.original_provider_id WHERE p.business_id = ? AND r.redo_date >= ?::date - 1 ORDER BY r.redo_date DESC",
                (rs, i) -> new Object[]{rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getDate(4).toLocalDate(), rs.getDate(5).toLocalDate(), rs.getBigDecimal(6), rs.getString(7)},
                businessId, from);

        for (int i = bookings.size() - 1; i >= 0; i--) {
            Booking b = bookings.get(i);
            if (b.start().isBefore(from.toInstant()) || !b.start().isBefore(toI)) continue;
            List<JsonNode> segs = segments(b.segments());
            JsonNode fixSeg = null;
            for (JsonNode s : segs) if (fixVariations.contains(s.path("serviceVariationId").asText())) fixSeg = s;
            boolean inSummary = !b.start().isBefore(summaryFrom.toInstant()) && b.start().isBefore(summaryToI);
            if (fixSeg != null) {
                Long fixerId = memberToProvider.get(fixSeg.path("teamMemberId").asText());
                String how;
                Long previous = previousMaster(bookings, i, memberToProvider, fixVariations);
                Long originalId = variationAuthor.get(fixSeg.path("serviceVariationId").asText());
                boolean attention = false;
                if (originalId != null) {
                    how = "service chosen";
                } else {
                    originalId = previous;
                    how = originalId == null ? "unknown" : "client's previous visit";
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
                        boolean onRedosPage = redoRows.stream().anyMatch(r -> (originalFinal == null || r[1].equals(originalFinal))
                                && Math.abs(java.time.temporal.ChronoUnit.DAYS.between((LocalDate) r[4], day)) <= 3);
                        // Nothing to move when the same master redoes her own work, so it needs no Redos entry.
                        boolean recorded = sameMaster || onRedosPage;
                        if (!onRedosPage && !sameMaster && actual != null && originalId != null && fixerId != null) {
                            toRecord.add(new AutoRedo(b.id(), b.customer(), day, originalId, fixerId, fixMinutes));
                        }
                        notes.add(new RedoNote(b.id(), b.start().toString(), WHEN.format(b.start().atZone(LA)), name(names, fixerId), name(names, originalId), b.client(),
                                fixMinutes + " min, " + timeSource, recorded));
                        // A matching Redos entry is already counted from the Redos table; every other redo is counted here.
                        if (inSummary && !onRedosPage && originalId != null) noteCount.merge(originalId, 1, Integer::sum);
                        if (originalId == null) {
                            fixes.add(new FixRow(b.id(), b.start().toString(), WHEN.format(b.start().atZone(LA)), b.status(), name(names, fixerId), fixMinutes, timeSource, "", how, b.client(), clip(b.note()), true));
                        }
                    }
                    continue;
                }
                fixes.add(new FixRow(b.id(), b.start().toString(), WHEN.format(b.start().atZone(LA)), b.status(), name(names, fixerId), fixMinutes, timeSource,
                        originalId == null ? "" : name(names, originalId), how, b.client(), clip(b.note()), attention));
                if (inSummary && "ACCEPTED".equals(b.status()) && originalId != null) fixCount.merge(originalId, 1, Integer::sum);
                continue;
            }
            if (!"ACCEPTED".equals(b.status())) continue;
            if (inSummary) {
                for (Long pid : providersOf(segs, memberToProvider)) mainCount.merge(pid, 1, Integer::sum);
            }
        }

        Map<Long, Integer> redoCount = new HashMap<>();
        List<RedoRow> redos = new ArrayList<>();
        for (Object[] r : redoRows) {
            redos.add(new RedoRow((Long) r[0], name(names, (Long) r[1]), name(names, (Long) r[2]), r[3].toString(), r[4].toString(), (java.math.BigDecimal) r[5], (String) r[6]));
            if (!((LocalDate) r[4]).isBefore(redoFrom) && ((LocalDate) r[4]).isBefore(redoTo)) redoCount.merge((Long) r[1], 1, Integer::sum);
        }
        List<SummaryRow> summary = new ArrayList<>();
        for (Map.Entry<Long, String> e : names.entrySet()) {
            int n = mainCount.getOrDefault(e.getKey(), 0), f = fixCount.getOrDefault(e.getKey(), 0);
            int r = redoCount.getOrDefault(e.getKey(), 0), c = noteCount.getOrDefault(e.getKey(), 0);
            if (n == 0 && f == 0 && r == 0 && c == 0) continue;
            summary.add(new SummaryRow(e.getKey(), e.getValue(), n, f, n == 0 ? 0 : Math.round(f * 1000.0 / n) / 10.0, r, c));
        }
        summary.sort((a, b) -> Integer.compare(b.bookings(), a.bookings()));
        return new Register(window, SUMMARY_DAYS, summary, fixes, notes, redos, toRecord);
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
