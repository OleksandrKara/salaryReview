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
    public record Procedure(LocalDate date, String kind, int actualMin, int bookedMin) {}

    public record Stats(int days, int procedures, Double avgProcedureMin, Double avgBookedMin, Double speedIndex, Double avgPrepMin, Double avgCleanupMin,
                        Double paidHoursPerDay, Double appointmentShare) {}

    public record MonthStats(int year, int month, Stats stats) {}

    public record Mine(boolean w2, int year, int month, Stats stats, List<MonthStats> history, List<Day> days, int prepTarget, int cleanupTarget) {}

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
        if (!w2) return new Mine(false, year, month, null, List.of(), List.of(), PREP_TARGET_MIN, CLEANUP_TARGET_MIN);
        LocalDate since = YearMonth.of(year, month).minusMonths(5).atDay(1);
        List<Day> days = loadDays(providerId, since);
        List<Procedure> procs = loadProcedures(providerId, since);
        YearMonth ym = YearMonth.of(year, month);
        List<MonthStats> history = new ArrayList<>();
        for (int i = 5; i >= 0; i--) {
            YearMonth m = ym.minusMonths(i);
            history.add(new MonthStats(m.getYear(), m.getMonthValue(), stats(days, procs, m.atDay(1), m.plusMonths(1).atDay(1))));
        }
        List<Day> thisMonth = days.stream().filter(d -> YearMonth.from(d.date()).equals(ym)).sorted(Comparator.comparing(Day::date).reversed()).toList();
        return new Mine(true, year, month, history.get(history.size() - 1).stats(), history, thisMonth, PREP_TARGET_MIN, CLEANUP_TARGET_MIN);
    }

    public Overview overview() {
        long businessId = businessContext.id();
        LocalDate today = LocalDate.now(LA);
        YearMonth now = YearMonth.from(today);
        LocalDate since = now.minusMonths(11).atDay(1);
        List<ProviderRow> rows = new ArrayList<>();
        List<Map<String, Object>> w2 = jdbc.queryForList("SELECT id, display_name FROM providers WHERE business_id = ? AND worker_type = 'W2' ORDER BY display_name", businessId);
        for (Map<String, Object> p : w2) {
            long id = ((Number) p.get("id")).longValue();
            List<Day> days = loadDays(id, since);
            List<Procedure> procs = loadProcedures(id, since);
            List<MonthStats> months = new ArrayList<>();
            for (int i = 11; i >= 0; i--) {
                YearMonth m = now.minusMonths(i);
                months.add(new MonthStats(m.getYear(), m.getMonthValue(), stats(days, procs, m.atDay(1), m.plusMonths(1).atDay(1))));
            }
            rows.add(new ProviderRow(id, (String) p.get("display_name"), months.get(months.size() - 1).stats(),
                    stats(days, procs, today.minusDays(44), today.plusDays(1)), stats(days, procs, since, today.plusDays(1)), months));
        }
        return new Overview(PREP_TARGET_MIN, CLEANUP_TARGET_MIN, rows);
    }

    private boolean isW2(long providerId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM providers WHERE id = ? AND business_id = ? AND worker_type = 'W2'", Integer.class, providerId, businessContext.id());
        return n != null && n > 0;
    }

    static Stats stats(List<Day> days, List<Procedure> procs, LocalDate from, LocalDate toExclusive) {
        List<Day> d = days.stream().filter(x -> !x.date().isBefore(from) && x.date().isBefore(toExclusive)).toList();
        List<Procedure> p = procs.stream().filter(x -> !x.date().isBefore(from) && x.date().isBefore(toExclusive)).toList();
        Double avgProc = p.isEmpty() ? null : round1(p.stream().mapToInt(Procedure::actualMin).average().orElse(0));
        Double avgBooked = p.isEmpty() ? null : round1(p.stream().mapToInt(Procedure::bookedMin).average().orElse(0));
        Double index = p.isEmpty() ? null : round2(p.stream().mapToInt(Procedure::actualMin).sum() / (double) p.stream().mapToInt(Procedure::bookedMin).sum());
        Double prep = d.isEmpty() ? null : round1(d.stream().mapToInt(Day::prepMin).average().orElse(0));
        Double cleanup = d.isEmpty() ? null : round1(d.stream().mapToInt(Day::cleanupMin).average().orElse(0));
        int paid = d.stream().mapToInt(Day::paidMin).sum();
        Double hours = d.isEmpty() ? null : round1(paid / 60.0 / d.size());
        Double share = paid == 0 ? null : round2(Math.min(1.0, d.stream().mapToInt(Day::appointmentMin).sum() / (double) paid));
        return new Stats(d.size(), p.size(), avgProc, avgBooked, index, prep, cleanup, hours, share);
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
        List<Procedure> out = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.closed() == null || r.members() > 1 || r.dur() <= 0) continue;
            String kind = classify(r.lines());
            if (kind == null) continue;
            LocalDate day = r.start().atZone(LA).toLocalDate();
            Instant next = null;
            for (int j = i + 1; j < rows.size(); j++) {
                if (rows.get(j).start().atZone(LA).toLocalDate().equals(day)) { next = rows.get(j).start(); break; }
                if (rows.get(j).start().atZone(LA).toLocalDate().isAfter(day)) break;
            }
            long mins = Duration.between(r.start(), r.closed()).toMinutes();
            if (next != null && r.closed().isAfter(next.plusSeconds(20 * 60L))) continue;
            if (mins < 25 || mins > 300) continue;
            out.add(new Procedure(day, kind, (int) mins, r.dur()));
        }
        return out;
    }

    /** "mani" or "pedi" for a plain gel-overlay manicure or pedicure; null for extensions, men's, repairs, express and combined visits. */
    static String classify(String lines) {
        if (lines == null || lines.isBlank()) return null;
        int mani = 0, pedi = 0;
        for (String n : lines.split(";")) {
            String low = n.toLowerCase(Locale.ROOT);
            if (low.contains("men’s") || low.contains("men's")) return null;
            for (String k : new String[]{"extension", "refill", "4 hand", "repair", "express", "japanese"}) if (low.contains(k)) return null;
            if (low.contains("manicure") && low.contains("gel-overlay")) mani++;
            if (low.contains("pedicure") && low.contains("gel-overlay")) pedi++;
        }
        if (mani + pedi != 1) return null;
        return mani == 1 ? "mani" : "pedi";
    }

    private long businessId() {
        return businessContext.id();
    }
}
