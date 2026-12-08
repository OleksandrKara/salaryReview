package com.salonreview.marketing;

import com.salonreview.config.CurrentBusinessContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Divisions (directions) of a business and which Google Ads campaign belongs to which. A business with one division
 * behaves exactly as before; nothing here is specific to a business id.
 */
@Service
public class DivisionService {

    public static final String SERVICES = "SERVICES";
    public static final String ACADEMY = "ACADEMY";

    /** Campaign names that mean courses; anything else is a studio service until the owner says otherwise. */
    private static final Pattern ACADEMY_NAME = Pattern.compile(
            "academy|course|training|\\bclass(es)?\\b|student|\\bbasic\\b|курс|обучен|академ",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS);

    public record Division(String key, String name) {}

    /** {@code auto}: assigned from the name, the owner has not chosen yet. */
    public record Assignment(long campaignId, String name, String division, boolean auto) {}

    /** NULL fields are "not set". */
    public record Assumptions(BigDecimal processingPct, BigDecimal processingFixed, BigDecimal materialPerStudent,
                              BigDecimal instructorPct, String updatedBy) {}

    private final JdbcTemplate jdbc;
    private final CurrentBusinessContext business;

    // Bumped whenever a campaign is moved to another division: the cached report numbers key on it.
    private static final java.util.concurrent.atomic.AtomicLong VERSION = new java.util.concurrent.atomic.AtomicLong();

    public static long version() {
        return VERSION.get();
    }

    public DivisionService(JdbcTemplate jdbc, CurrentBusinessContext business) {
        this.jdbc = jdbc;
        this.business = business;
    }

    /** At least one: a business without rows has Services only. */
    public List<Division> list() {
        List<Division> out = jdbc.query("SELECT key, name FROM business_division WHERE business_id = ? ORDER BY sort_order, key",
                (rs, i) -> new Division(rs.getString(1), rs.getString(2)), business.id());
        return out.isEmpty() ? List.of(new Division(SERVICES, "Services")) : out;
    }

    /** The division that takes whatever nothing else claims. */
    public static String fallback(List<Division> divisions) {
        return divisions.stream().anyMatch(d -> SERVICES.equals(d.key())) ? SERVICES : divisions.get(0).key();
    }

    static String guess(String campaignName, List<Division> divisions) {
        boolean academy = campaignName != null && ACADEMY_NAME.matcher(campaignName.replace('_', ' ')).find()
                && divisions.stream().anyMatch(d -> ACADEMY.equals(d.key()));
        return academy ? ACADEMY : fallback(divisions);
    }

    /** Every campaign the Ads sync knows, under its latest name. */
    public Map<Long, Assignment> assignments() {
        List<Division> divisions = list();
        Map<Long, String> chosen = new java.util.HashMap<>();
        jdbc.query("SELECT campaign_id, division_key FROM ad_campaign_division WHERE business_id = ?",
                rs -> { chosen.put(rs.getLong(1), rs.getString(2)); }, business.id());
        Map<Long, Assignment> out = new LinkedHashMap<>();
        jdbc.query("SELECT campaign_id, (array_agg(campaign_name ORDER BY day DESC))[1] FROM google_ads_daily "
                + "WHERE business_id = ? GROUP BY campaign_id ORDER BY max(day) DESC, campaign_id", rs -> {
            long id = rs.getLong(1);
            String name = rs.getString(2);
            String manual = chosen.get(id);
            out.put(id, new Assignment(id, name, manual != null ? manual : guess(name, divisions), manual == null));
        }, business.id());
        return out;
    }

    /** {@code division} null returns the campaign to the automatic rule. */
    public void assign(long campaignId, String division, String by) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM google_ads_daily WHERE business_id = ? AND campaign_id = ?)",
                Boolean.class, business.id(), campaignId))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such campaign");
        }
        VERSION.incrementAndGet();
        if (division == null || division.isBlank()) {
            jdbc.update("DELETE FROM ad_campaign_division WHERE business_id = ? AND campaign_id = ?", business.id(), campaignId);
            return;
        }
        require(division);
        jdbc.update("INSERT INTO ad_campaign_division (business_id, campaign_id, division_key, updated_by) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (business_id, campaign_id) DO UPDATE SET division_key = EXCLUDED.division_key, "
                        + "updated_by = EXCLUDED.updated_by, updated_at = now()",
                business.id(), campaignId, division, by);
    }

    public Division require(String key) {
        return list().stream().filter(d -> d.key().equals(key)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no such division"));
    }

    public Map<String, Assumptions> assumptions() {
        Map<String, Assumptions> out = new java.util.HashMap<>();
        jdbc.query("SELECT division_key, processing_pct, processing_fixed, material_per_student, instructor_pct, updated_by "
                + "FROM division_assumptions WHERE business_id = ?", rs -> {
            out.put(rs.getString(1), new Assumptions(rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getBigDecimal(4),
                    rs.getBigDecimal(5), rs.getString(6)));
        }, business.id());
        return out;
    }

    public void saveAssumptions(String division, Assumptions a, String by) {
        require(division);
        if (SERVICES.equals(division)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Services costs are saved with /api/margins");
        check(a.processingPct(), 99.99, "processing fee percent");
        check(a.processingFixed(), 100, "processing fee per payment");
        check(a.materialPerStudent(), 10000, "materials per student");
        check(a.instructorPct(), 99.99, "instructor share");
        jdbc.update("INSERT INTO division_assumptions (business_id, division_key, processing_pct, processing_fixed, material_per_student, "
                        + "instructor_pct, updated_by) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (business_id, division_key) DO UPDATE SET "
                        + "processing_pct = EXCLUDED.processing_pct, processing_fixed = EXCLUDED.processing_fixed, "
                        + "material_per_student = EXCLUDED.material_per_student, instructor_pct = EXCLUDED.instructor_pct, "
                        + "updated_by = EXCLUDED.updated_by, updated_at = now()",
                business.id(), division, a.processingPct(), a.processingFixed(), a.materialPerStudent(), a.instructorPct(), by);
    }

    private static void check(BigDecimal v, double max, String what) {
        if (v != null && (v.signum() < 0 || v.compareTo(BigDecimal.valueOf(max)) > 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, what + " is out of range");
        }
    }
}
