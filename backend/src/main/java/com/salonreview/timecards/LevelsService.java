package com.salonreview.timecards;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.square.QualityRegisterService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * The five levels of an hourly (W2) master and where she stands against them. Nothing here changes a level or pay: the owner sets the
 * level, and the system shows who qualifies for the next one and who no longer meets their own, over the last 90 days.
 *
 * Pace is the average real time of a manicure with no add-ons (add-ons are checked against norms, not against levels). Before and after
 * are the minutes clocked in before the first and after the last client. Fixes are per 100 bookings, redos are counted.
 */
@Service
public class LevelsService {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    public static final int WINDOW_DAYS = 90;
    static final int MIN_PROCEDURES = 8;
    static final int MIN_DAYS = 8;
    static final int MAX_REDOS = 2;

    /** rate in dollars per hour; pace limit in minutes; fixes per 100 bookings (null: no limit); before/after limit in minutes (null: none); bonus per procedure over a count in a half month. */
    public record Level(int n, double rate, int maxPaceMin, Integer maxFixesPer100, Integer maxRedos, Integer maxPrepMin, Integer maxCleanupMin, Integer bonusOver, Integer bonusPer) {}

    static final List<Level> LADDER = List.of(
            new Level(1, 18.50, 180, null, null, null, null, null, null),
            new Level(2, 20.00, 150, 8, MAX_REDOS, null, null, null, null),
            new Level(3, 21.00, 120, 5, MAX_REDOS, 10, 10, 30, 10),
            new Level(4, 23.50, 90, 3, MAX_REDOS, 10, 10, 30, 15),
            new Level(5, 27.00, 60, 2, MAX_REDOS, 10, 10, 25, 15));

    /** One requirement: key PACE, FIXES, REDOS, PREP or CLEANUP; met is null when there is not enough data to say. */
    public record Req(String key, Double actual, double limit, Boolean met) {}

    public record LevelView(int n, double rate, Integer bonusOver, Integer bonusPer, List<Req> requirements, boolean eligible, boolean unknown, Integer monthlyEstimate) {}

    public record Metrics(Double paceMin, int paceN, Double prepMin, Double cleanupMin, int days, Double fixesPer100, int redos, int bookings, double hoursPerMonth, int windowDays) {}

    /** status: UP (qualifies for the next level), DOWN (misses a requirement of the current level), OK, NO_DATA, NO_LEVEL. */
    public record Growth(Long providerId, String name, Integer level, String status, Integer qualifiesFor, List<String> failing, Metrics metrics, List<LevelView> levels) {}

    private final JdbcTemplate jdbc;
    private final CurrentBusinessContext businessContext;
    private final WorkTimeService workTime;
    private final QualityRegisterService quality;

    public LevelsService(JdbcTemplate jdbc, CurrentBusinessContext businessContext, WorkTimeService workTime, QualityRegisterService quality) {
        this.jdbc = jdbc;
        this.businessContext = businessContext;
        this.workTime = workTime;
        this.quality = quality;
    }

    public Growth growth(long providerId) {
        long businessId = businessContext.id();
        String name = jdbc.queryForObject("SELECT display_name FROM providers WHERE id = ? AND business_id = ?", String.class, providerId, businessId);
        List<Integer> set = jdbc.queryForList("SELECT level FROM provider_level WHERE business_id = ? AND provider_id = ?", Integer.class, businessId, providerId);
        Integer level = set.isEmpty() ? null : set.get(0);
        LocalDate today = LocalDate.now(LA);
        LocalDate from = today.minusDays(WINDOW_DAYS - 1);
        List<WorkTimeService.Day> days = workTime.loadDays(providerId, from);
        List<WorkTimeService.Procedure> procs = workTime.loadProcedures(providerId, from);
        QualityRegisterService.WindowCounts q = quality.windowCounts(providerId, WINDOW_DAYS);
        Metrics m = metrics(days, procs, q, from, today);
        List<LevelView> views = new ArrayList<>();
        for (Level l : LADDER) views.add(view(l, m));
        return decide(providerId, name, level, m, views);
    }

    static Metrics metrics(List<WorkTimeService.Day> days, List<WorkTimeService.Procedure> procs, QualityRegisterService.WindowCounts q, LocalDate from, LocalDate today) {
        WorkTimeService.Stats s = WorkTimeService.stats(days, procs, from, today.plusDays(1));
        WorkTimeService.KindStat mani = s.manicure();
        Double pace = mani == null ? null : mani.cleanAvgMin();
        int paceN = mani == null ? 0 : mani.cleanN();
        long paid = days.stream().filter(d -> !d.date().isBefore(from) && !d.date().isAfter(today)).mapToLong(WorkTimeService.Day::paidMin).sum();
        Double fixes = q.bookings() == 0 ? null : Math.round(q.fixes() * 1000.0 / q.bookings()) / 10.0;
        return new Metrics(pace, paceN, s.avgPrepMin(), s.avgCleanupMin(), s.days(), fixes, q.redos(), q.bookings(), Math.round(paid / 60.0 / (WINDOW_DAYS / 30.0) * 10) / 10.0, WINDOW_DAYS);
    }

    static LevelView view(Level l, Metrics m) {
        List<Req> reqs = new ArrayList<>();
        reqs.add(new Req("PACE", m.paceN() >= MIN_PROCEDURES ? m.paceMin() : null, l.maxPaceMin(), m.paceN() >= MIN_PROCEDURES && m.paceMin() != null ? m.paceMin() <= l.maxPaceMin() : null));
        if (l.maxFixesPer100() != null) {
            boolean enough = m.bookings() >= 20 && m.fixesPer100() != null;
            reqs.add(new Req("FIXES", enough ? m.fixesPer100() : null, l.maxFixesPer100(), enough ? m.fixesPer100() <= l.maxFixesPer100() : null));
        }
        if (l.maxRedos() != null) reqs.add(new Req("REDOS", (double) m.redos(), l.maxRedos(), m.redos() <= l.maxRedos()));
        if (l.maxPrepMin() != null) {
            boolean enough = m.days() >= MIN_DAYS && m.prepMin() != null;
            reqs.add(new Req("PREP", enough ? m.prepMin() : null, l.maxPrepMin(), enough ? m.prepMin() <= l.maxPrepMin() : null));
        }
        if (l.maxCleanupMin() != null) {
            boolean enough = m.days() >= MIN_DAYS && m.cleanupMin() != null;
            reqs.add(new Req("CLEANUP", enough ? m.cleanupMin() : null, l.maxCleanupMin(), enough ? m.cleanupMin() <= l.maxCleanupMin() : null));
        }
        boolean eligible = reqs.stream().allMatch(r -> Boolean.TRUE.equals(r.met()));
        boolean unknown = reqs.stream().anyMatch(r -> r.met() == null) && reqs.stream().noneMatch(r -> Boolean.FALSE.equals(r.met()));
        double halfMonth = m.bookings() / 6.0; // 90 days are six half months
        double bonus = l.bonusOver() == null ? 0 : 2 * Math.max(0, halfMonth - l.bonusOver()) * l.bonusPer();
        int estimate = (int) Math.round(m.hoursPerMonth() * l.rate() + bonus);
        return new LevelView(l.n(), l.rate(), l.bonusOver(), l.bonusPer(), reqs, eligible, unknown, estimate);
    }

    static Growth decide(Long providerId, String name, Integer level, Metrics m, List<LevelView> views) {
        Integer qualifies = null;
        for (LevelView v : views) if (v.eligible()) qualifies = v.n();
        List<String> failing = new ArrayList<>();
        String status;
        if (level == null) {
            status = "NO_LEVEL";
        } else {
            LevelView cur = views.get(level - 1);
            cur.requirements().stream().filter(r -> Boolean.FALSE.equals(r.met())).forEach(r -> failing.add(r.key()));
            if (!failing.isEmpty()) status = "DOWN";
            else if (level < 5 && views.get(level).eligible()) status = "UP";
            else if (cur.unknown()) status = "NO_DATA";
            else status = "OK";
        }
        return new Growth(providerId, name, level, status, qualifies, failing, m, views);
    }

    public List<Growth> overview() {
        List<Growth> out = new ArrayList<>();
        for (Map<String, Object> p : jdbc.queryForList("SELECT id FROM providers WHERE business_id = ? AND worker_type IN ('W2', 'W2_COMMISSION') ORDER BY display_name", businessContext.id())) {
            out.add(growth(((Number) p.get("id")).longValue()));
        }
        return out;
    }

    public void setLevel(long providerId, Integer level, String by) {
        long businessId = businessContext.id();
        Integer ok = jdbc.queryForObject("SELECT count(*) FROM providers WHERE id = ? AND business_id = ? AND worker_type IN ('W2', 'W2_COMMISSION')", Integer.class, providerId, businessId);
        if (ok == null || ok == 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "only hourly (W2) masters have levels");
        if (level == null) {
            jdbc.update("DELETE FROM provider_level WHERE business_id = ? AND provider_id = ?", businessId, providerId);
            return;
        }
        if (level < 1 || level > 5) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "level must be 1 to 5");
        jdbc.update("INSERT INTO provider_level (business_id, provider_id, level, set_by, set_at) VALUES (?, ?, ?, ?, now()) "
                + "ON CONFLICT (business_id, provider_id) DO UPDATE SET level = EXCLUDED.level, set_by = EXCLUDED.set_by, set_at = now()", businessId, providerId, level, by);
    }
}
