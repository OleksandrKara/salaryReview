package com.salonreview.timecards;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.config.CurrentBusinessContext;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * How a W2 master spends her paid time: how fast she does a manicure or pedicure (from the checkout time, so it cannot be nudged), and
 * how long she is clocked in before her first and after her last appointment (from the Square timecards). Targets are 10 minutes each.
 * Read only, nothing here changes pay.
 */
@Service
public class WorkTimeService {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final int PREP_TARGET_MIN = 10;
    public static final int CLEANUP_TARGET_MIN = 10;

    /** One clocked day: minutes before the first appointment, after the last one, paid minutes, and booked appointment minutes. */
    public record Day(LocalDate date, int prepMin, int cleanupMin, int paidMin, int appointmentMin, int appointments) {}

    /** One finished manicure or pedicure: checkout minus start, against the booked minutes. */
    public record Procedure(LocalDate date, String kind, int actualMin, int bookedMin, int addOns, int dayWorkMin, int dayAppointments) {}

    /** One kind of service in a period: how many, the average real minutes, and the average without any add-ons (design, removal, chrome...). */
    public record KindStat(String kind, int n, double avgMin, double avgBookedMin, int cleanN, Double cleanAvgMin, Double allInAvgMin, Double allInCleanAvgMin) {}

    public record Stats(int days, int procedures, Double avgProcedureMin, Double avgBookedMin, Double speedIndex, Double avgPrepMin, Double avgCleanupMin,
                        Double paidHoursPerDay, Double appointmentShare, KindStat manicure, List<KindStat> kinds) {}

    public record MonthStats(int year, int month, Stats stats) {}

    public record Mine(boolean w2, int year, int month, Stats stats, Stats last12, List<MonthStats> history, List<Day> days, int prepTarget, int cleanupTarget) {}

    public record ProviderRow(Long providerId, String name, Stats thisMonth, Stats last45, Stats allTime, List<MonthStats> months) {}

    public record Overview(int prepTarget, int cleanupTarget, List<ProviderRow> providers) {}

    private final JdbcTemplate jdbc;
    private final CurrentBusinessContext businessContext;

    public WorkTimeService(JdbcTemplate jdbc, CurrentBusinessContext businessContext) {
        this.jdbc = jdbc;
        this.businessContext = businessContext;
    }

    public Mine mine(long providerId, int year, int month) {
        boolean w2 = isW2(providerId);
        if (!w2) return new Mine(false, year, month, null, null, List.of(), List.of(), PREP_TARGET_MIN, CLEANUP_TARGET_MIN);
        LocalDate since = YearMonth.of(year, month).minusMonths(MAX_MONTHS - 1).atDay(1);
        List<Day> days = loadDays(providerId, since);
        List<Procedure> procs = loadProcedures(providerId, since);
        YearMonth ym = YearMonth.of(year, month);
        List<MonthStats> history = monthsFor(days, procs, ym);
        List<Day> thisMonth = days.stream().filter(d -> YearMonth.from(d.date()).equals(ym)).sorted(Comparator.comparing(Day::date).reversed()).toList();
        return new Mine(true, year, month, history.get(history.size() - 1).stats(), stats(days, procs, ym.minusMonths(11).atDay(1), ym.plusMonths(1).atDay(1)), history, thisMonth, PREP_TARGET_MIN, CLEANUP_TARGET_MIN);
    }

    public Overview overview() {
        long businessId = businessContext.id();
        LocalDate today = LocalDate.now(LA);
        YearMonth now = YearMonth.from(today);
        LocalDate since = now.minusMonths(MAX_MONTHS - 1).atDay(1);
        List<ProviderRow> rows = new ArrayList<>();
        List<Map<String, Object>> w2 = jdbc.queryForList("SELECT id, display_name FROM providers WHERE business_id = ? AND worker_type IN ('W2', 'W2_COMMISSION') ORDER BY display_name", businessId);
        for (Map<String, Object> p : w2) {
            long id = ((Number) p.get("id")).longValue();
            List<Day> days = loadDays(id, since);
            List<Procedure> procs = loadProcedures(id, since);
            List<MonthStats> months = monthsFor(days, procs, now);
            rows.add(new ProviderRow(id, (String) p.get("display_name"), months.get(months.size() - 1).stats(),
                    stats(days, procs, today.minusDays(44), today.plusDays(1)), stats(days, procs, now.minusMonths(11).atDay(1), today.plusDays(1)), months));
        }
        return new Overview(PREP_TARGET_MIN, CLEANUP_TARGET_MIN, rows);
    }

    static final int MAX_MONTHS = 36;

    /** Every month from the first one with data up to {@code last} (at most 36), so a chart can show the whole paid history. */
    static List<MonthStats> monthsFor(List<Day> days, List<Procedure> procs, YearMonth last) {
        YearMonth first = last;
        for (Day d : days) if (YearMonth.from(d.date()).isBefore(first)) first = YearMonth.from(d.date());
        for (Procedure p : procs) if (YearMonth.from(p.date()).isBefore(first)) first = YearMonth.from(p.date());
        if (first.isBefore(last.minusMonths(MAX_MONTHS - 1))) first = last.minusMonths(MAX_MONTHS - 1);
        // at least 12 months so a young history still draws a calm chart
        if (first.isAfter(last.minusMonths(11))) first = last.minusMonths(11);
        List<MonthStats> out = new ArrayList<>();
        for (YearMonth m = first; !m.isAfter(last); m = m.plusMonths(1)) {
            out.add(new MonthStats(m.getYear(), m.getMonthValue(), stats(days, procs, m.atDay(1), m.plusMonths(1).atDay(1))));
        }
        return out;
    }

    private boolean isW2(long providerId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM providers WHERE id = ? AND business_id = ? AND worker_type IN ('W2', 'W2_COMMISSION')", Integer.class, providerId, businessContext.id());
        return n != null && n > 0;
    }

    static Stats stats(List<Day> days, List<Procedure> procs, LocalDate from, LocalDate toExclusive) {
        List<Day> d = days.stream().filter(x -> !x.date().isBefore(from) && x.date().isBefore(toExclusive)).toList();
        List<Procedure> inRange = procs.stream().filter(x -> !x.date().isBefore(from) && x.date().isBefore(toExclusive)).toList();
        List<Procedure> p = inRange.stream().filter(x -> x.kind().equals("MANICURE") || x.kind().equals("PEDICURE")).toList();
        java.util.Map<LocalDate, Integer> paidByDay = new HashMap<>();
        for (Day x : d) paidByDay.put(x.date(), x.paidMin());
        List<KindStat> kinds = kindStats(inRange, paidByDay);
        KindStat manicure = kinds.stream().filter(k -> k.kind().equals("MANICURE")).findFirst().orElse(null);
        Double avgProc = p.isEmpty() ? null : round1(p.stream().mapToInt(Procedure::actualMin).average().orElse(0));
        Double avgBooked = p.isEmpty() ? null : round1(p.stream().mapToInt(Procedure::bookedMin).average().orElse(0));
        Double index = p.isEmpty() ? null : round2(p.stream().mapToInt(Procedure::actualMin).sum() / (double) p.stream().mapToInt(Procedure::bookedMin).sum());
        Double prep = d.isEmpty() ? null : round1(d.stream().mapToInt(Day::prepMin).average().orElse(0));
        Double cleanup = d.isEmpty() ? null : round1(d.stream().mapToInt(Day::cleanupMin).average().orElse(0));
        int paid = d.stream().mapToInt(Day::paidMin).sum();
        Double hours = d.isEmpty() ? null : round1(paid / 60.0 / d.size());
        Double share = paid == 0 ? null : round2(Math.min(1.0, d.stream().mapToInt(Day::appointmentMin).sum() / (double) paid));
        return new Stats(d.size(), p.size(), avgProc, avgBooked, index, prep, cleanup, hours, share, manicure, kinds);
    }

    /** Minutes of the procedure plus its share of the day's paid time that went to nothing else: before the first client, after the last, and the gaps. Null when the day has no timecard. */
    static Double allIn(Procedure p, Map<LocalDate, Integer> paidByDay) {
        Integer paid = paidByDay.get(p.date());
        if (paid == null || p.dayAppointments() <= 0) return null;
        return p.actualMin() + Math.max(0, paid - p.dayWorkMin()) / (double) p.dayAppointments();
    }

    static List<KindStat> kindStats(List<Procedure> procs, Map<LocalDate, Integer> paidByDay) {
        Map<String, List<Procedure>> by = new java.util.LinkedHashMap<>();
        for (String k : KINDS) by.put(k, new ArrayList<>());
        for (Procedure x : procs) by.computeIfAbsent(x.kind(), k -> new ArrayList<>()).add(x);
        List<KindStat> out = new ArrayList<>();
        for (Map.Entry<String, List<Procedure>> e : by.entrySet()) {
            List<Procedure> l = e.getValue();
            if (l.isEmpty()) continue;
            List<Procedure> clean = l.stream().filter(x -> x.addOns() == 0).toList();
            out.add(new KindStat(e.getKey(), l.size(), round1(l.stream().mapToInt(Procedure::actualMin).average().orElse(0)),
                    round1(l.stream().mapToInt(Procedure::bookedMin).average().orElse(0)), clean.size(),
                    clean.isEmpty() ? null : round1(clean.stream().mapToInt(Procedure::actualMin).average().orElse(0)),
                    avgAllIn(l, paidByDay), avgAllIn(clean, paidByDay)));
        }
        return out;
    }

    private static Double avgAllIn(List<Procedure> l, Map<LocalDate, Integer> paidByDay) {
        double sum = 0;
        int n = 0;
        for (Procedure p : l) {
            Double a = allIn(p, paidByDay);
            if (a != null) { sum += a; n++; }
        }
        return n == 0 ? null : round1(sum / n);
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    /** Clocked days from the Square timecard mirror against the master's accepted bookings that day. Early or late clocking counts as 0, not negative. */
    List<Day> loadDays(long providerId, LocalDate since) {
        Map<LocalDate, List<Instant[]>> appts = new HashMap<>();
        jdbc.query("SELECT b.start_at, (SELECT coalesce(sum((s->>'durationMinutes')::int), 0) FROM jsonb_array_elements(b.appointment_segments_json) s) "
                        + "FROM square_booking b WHERE b.business_id = ? AND b.status = 'ACCEPTED' AND b.start_at >= ?::date - 1 AND EXISTS ("
                        + "SELECT 1 FROM provider_square_member m WHERE m.provider_id = ? AND b.appointment_segments_json::text LIKE '%' || m.square_team_member_id || '%')",
                rs -> {
                    Instant start = rs.getTimestamp(1).toInstant();
                    appts.computeIfAbsent(start.atZone(LA).toLocalDate(), k -> new ArrayList<>()).add(new Instant[]{start, start.plusSeconds(rs.getInt(2) * 60L)});
                }, businessId(), java.sql.Date.valueOf(since), providerId);
        List<Day> out = new ArrayList<>();
        jdbc.query("SELECT work_date, start_at, end_at, breaks_json FROM square_timecard_mirror WHERE business_id = ? AND provider_id = ? AND NOT deleted "
                        + "AND end_at IS NOT NULL AND work_date >= ? ORDER BY work_date",
                rs -> {
                    LocalDate day = rs.getDate(1).toLocalDate();
                    List<Instant[]> a = appts.get(day);
                    if (a == null || a.isEmpty()) return;
                    Instant in = rs.getTimestamp(2).toInstant(), outAt = rs.getTimestamp(3).toInstant();
                    Instant first = a.stream().map(x -> x[0]).min(Comparator.naturalOrder()).orElseThrow();
                    Instant last = a.stream().map(x -> x[1]).max(Comparator.naturalOrder()).orElseThrow();
                    long span = Duration.between(in, outAt).toMinutes() - unpaidBreakMinutes(rs.getString(4));
                    int apptMin = a.stream().mapToInt(x -> (int) Duration.between(x[0], x[1]).toMinutes()).sum();
                    out.add(new Day(day, (int) Math.max(0, Duration.between(in, first).toMinutes()), (int) Math.max(0, Duration.between(last, outAt).toMinutes()),
                            (int) Math.max(0, span), apptMin, a.size()));
                }, businessId(), providerId, java.sql.Date.valueOf(since));
        return out;
    }

    static long unpaidBreakMinutes(String json) {
        if (json == null || json.isBlank() || "[]".equals(json)) return 0;
        long total = 0;
        try {
            for (JsonNode b : JSON.readTree(json)) {
                if (b.path("is_paid").asBoolean(true) || !b.hasNonNull("end_at")) continue;
                total += Duration.between(OffsetDateTime.parse(b.path("start_at").asText()), OffsetDateTime.parse(b.path("end_at").asText())).toMinutes();
            }
        } catch (Exception e) {
            return 0;
        }
        return total;
    }

    /** Single manicure or pedicure bookings of one master, finished by one checkout, as in the speed analysis done for the levels plan. */
    List<Procedure> loadProcedures(long providerId, LocalDate since) {
        record Row(String id, Instant start, int dur, int members, Instant closed, String lines) {}
        List<Row> rows = jdbc.query("SELECT b.square_booking_id, b.start_at, "
                        + "(SELECT coalesce(sum((s->>'durationMinutes')::int), 0) FROM jsonb_array_elements(b.appointment_segments_json) s WHERE s->>'teamMemberId' = m.square_team_member_id), "
                        + "(SELECT count(DISTINCT s->>'teamMemberId') FROM jsonb_array_elements(b.appointment_segments_json) s), o.closed_at, "
                        + "(SELECT string_agg(l->>'name', ';') FROM jsonb_array_elements(o.line_items_json) l) "
                        + "FROM square_booking b JOIN provider_square_member m ON m.provider_id = ? AND b.appointment_segments_json::text LIKE '%' || m.square_team_member_id || '%' "
                        + "LEFT JOIN LATERAL (SELECT closed_at, line_items_json FROM square_order o WHERE o.business_id = b.business_id AND o.square_customer_id = b.square_customer_id "
                        + "AND o.state = 'COMPLETED' AND o.closed_at BETWEEN b.start_at AND b.start_at + interval '6 hours' ORDER BY o.closed_at LIMIT 1) o ON true "
                        + "WHERE b.business_id = ? AND b.status = 'ACCEPTED' AND b.start_at >= ?::date ORDER BY b.start_at",
                (rs, i) -> new Row(rs.getString(1), rs.getTimestamp(2).toInstant(), rs.getInt(3), rs.getInt(4),
                        rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant(), rs.getString(6)),
                providerId, businessId(), java.sql.Date.valueOf(since));
        // Per appointment: the real minutes when a checkout tells them, otherwise the booked ones; summed per day for the overhead share.
        record Timed(Row row, int minutes, Classified cl) {}
        Map<LocalDate, List<Timed>> byDay = new java.util.LinkedHashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.dur() <= 0) continue;
            LocalDate day = r.start().atZone(LA).toLocalDate();
            int minutes = r.dur();
            Classified cl = null;
            if (r.closed() != null && r.members() <= 1) {
                Instant next = null;
                for (int j = i + 1; j < rows.size(); j++) {
                    LocalDate dj = rows.get(j).start().atZone(LA).toLocalDate();
                    if (dj.equals(day)) { next = rows.get(j).start(); break; }
                    if (dj.isAfter(day)) break;
                }
                long mins = Duration.between(r.start(), r.closed()).toMinutes();
                boolean ok = !(next != null && r.closed().isAfter(next.plusSeconds(20 * 60L))) && mins >= 25 && mins <= 300;
                if (ok) {
                    minutes = (int) mins;
                    cl = classify(r.lines());
                }
            }
            byDay.computeIfAbsent(day, k -> new ArrayList<>()).add(new Timed(r, minutes, cl));
        }
        List<Procedure> out = new ArrayList<>();
        for (Map.Entry<LocalDate, List<Timed>> e : byDay.entrySet()) {
            int work = e.getValue().stream().mapToInt(Timed::minutes).sum();
            for (Timed t : e.getValue()) {
                if (t.cl() == null) continue;
                out.add(new Procedure(e.getKey(), t.cl().kind(), t.minutes(), t.row().dur(), t.cl().addOns(), work, e.getValue().size()));
            }
        }
        return out;
    }

    /** The kinds shown, most common first. */
    static final List<String> KINDS = List.of("MANICURE", "PEDICURE", "MANICURE_NO_POLISH", "PEDICURE_NO_POLISH", "EXPRESS", "JAPANESE", "EXTENSION", "MENS_MANICURE", "MENS_PEDICURE");

    record Classified(String kind, int addOns) {}

    private static final String[] ADD_ONS = {"design", "removal", "chrome", "ombre", "polish application", "strengthening", "single nail extension", "repair", "french"};

    /**
     * The main service of a checkout and how many add-ons came with it, or null when there is no single main service
     * (two main services, a four-hands visit, only fees and fixes). Add-ons add time, so they are counted, not hidden.
     */
    static Classified classify(String lines) {
        if (lines == null || lines.isBlank()) return null;
        String main = null;
        int addOns = 0;
        for (String n : lines.split(";")) {
            String low = n.toLowerCase(Locale.ROOT).trim();
            if (low.isEmpty()) continue;
            if (low.contains("4 hand")) return null;
            String kind = mainKind(low);
            if (kind != null) {
                if (main != null) return null;
                main = kind;
            } else {
                for (String a : ADD_ONS) if (low.contains(a)) { addOns++; break; }
            }
        }
        return main == null ? null : new Classified(main, addOns);
    }

    private static String mainKind(String low) {
        boolean mani = low.contains("manicure"), pedi = low.contains("pedicure");
        if (low.contains("single nail extension") || low.startsWith("fix") || low.contains("repair")) return null;
        boolean men = low.contains("men’s") || low.contains("men's");
        if (men) return mani ? "MENS_MANICURE" : pedi ? "MENS_PEDICURE" : null;
        if (low.contains("japanese")) return "JAPANESE";
        if (low.contains("express")) return "EXPRESS";
        if (low.contains("gel nail extension") || low.contains("refill extension")) return "EXTENSION";
        if (mani && low.contains("no polish")) return "MANICURE_NO_POLISH";
        if (pedi && low.contains("no polish")) return "PEDICURE_NO_POLISH";
        if (mani && (low.contains("gel-overlay") || low.contains("russian"))) return "MANICURE";
        if (pedi && low.contains("gel-overlay")) return "PEDICURE";
        return null;
    }

    private long businessId() {
        return businessContext.id();
    }
}
