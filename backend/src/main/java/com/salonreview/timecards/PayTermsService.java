package com.salonreview.timecards;

import com.salonreview.timecards.PieceRateEngine.Terms;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** Reads and saves the pay terms of W2 employees paid a percentage, and the minimum wage in force on a date. */
@Service
public class PayTermsService {

    public record Stored(Terms terms, String revenueBasis, LocalDate effectiveFrom, LocalDate effectiveTo) {}

    private final JdbcTemplate jdbc;

    public PayTermsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The terms in force for the person on that date, with the minimum wage of that date filled in. */
    public Optional<Stored> on(Long businessId, Long providerId, LocalDate date) {
        List<Stored> rows = jdbc.query("""
                SELECT percent, downtime_rate_cents, bonus_threshold, bonus_cents, guarantee_percent, revenue_basis,
                       effective_from, effective_to
                FROM provider_pay_terms
                WHERE business_id = ? AND provider_id = ? AND effective_from <= ?
                  AND (effective_to IS NULL OR effective_to >= ?)
                ORDER BY effective_from DESC LIMIT 1""",
                (rs, i) -> new Stored(new Terms(rs.getBigDecimal(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        minimumWageCents(date), rs.getBigDecimal(5)), rs.getString(6),
                        rs.getDate(7).toLocalDate(), rs.getDate(8) == null ? null : rs.getDate(8).toLocalDate()),
                businessId, providerId, java.sql.Date.valueOf(date), java.sql.Date.valueOf(date));
        return rows.stream().findFirst();
    }

    /** The newest row for the person, including one that starts in the future (what the settings page shows). */
    public Optional<Stored> latest(Long businessId, Long providerId) {
        List<Stored> rows = jdbc.query("""
                SELECT percent, downtime_rate_cents, bonus_threshold, bonus_cents, guarantee_percent, revenue_basis,
                       effective_from, effective_to
                FROM provider_pay_terms WHERE business_id = ? AND provider_id = ?
                ORDER BY effective_from DESC LIMIT 1""",
                (rs, i) -> new Stored(new Terms(rs.getBigDecimal(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        minimumWageCents(rs.getDate(7).toLocalDate()), rs.getBigDecimal(5)), rs.getString(6),
                        rs.getDate(7).toLocalDate(), rs.getDate(8) == null ? null : rs.getDate(8).toLocalDate()),
                businessId, providerId);
        return rows.stream().findFirst();
    }

    /** City minimum wage in cents in force on the date (the latest row that started on or before it). */
    public int minimumWageCents(LocalDate date) {
        List<Integer> r = jdbc.queryForList("SELECT cents FROM minimum_wage_rate WHERE effective_from <= ? "
                + "ORDER BY effective_from DESC LIMIT 1", Integer.class, java.sql.Date.valueOf(date));
        if (r.isEmpty()) throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "No minimum wage is set for " + date);
        return r.get(0);
    }

    /** Starts new terms on {@code from}; the open row, if any, ends the day before. */
    @Transactional
    public void start(Long businessId, Long providerId, BigDecimal percent, int downtimeRateCents, int bonusThreshold,
                      int bonusCents, BigDecimal guaranteePercent, String revenueBasis, LocalDate from) {
        if (percent == null || percent.signum() <= 0 || percent.compareTo(BigDecimal.ONE) >= 0) throw bad("Percent must be between 0 and 100");
        if (downtimeRateCents < 1) throw bad("The downtime rate must be positive");
        if (!"GROSS".equals(revenueBasis) && !"NET".equals(revenueBasis)) throw bad("Revenue basis must be GROSS or NET");
        if (guaranteePercent != null && (guaranteePercent.signum() <= 0 || guaranteePercent.compareTo(BigDecimal.ONE) >= 0)) {
            throw bad("The guarantee must be between 0 and 100 percent");
        }
        Integer type = jdbc.queryForObject("SELECT count(*) FROM providers WHERE id = ? AND business_id = ? AND worker_type = 'W2_COMMISSION'",
                Integer.class, providerId, businessId);
        if (type == null || type == 0) throw bad("Only a W2 employee paid a percentage has pay terms");
        jdbc.update("DELETE FROM provider_pay_terms WHERE business_id = ? AND provider_id = ? AND effective_from >= ?",
                businessId, providerId, java.sql.Date.valueOf(from));
        jdbc.update("UPDATE provider_pay_terms SET effective_to = ? WHERE business_id = ? AND provider_id = ? AND effective_to IS NULL",
                java.sql.Date.valueOf(from.minusDays(1)), businessId, providerId);
        jdbc.update("INSERT INTO provider_pay_terms (business_id, provider_id, percent, downtime_rate_cents, bonus_threshold, "
                        + "bonus_cents, guarantee_percent, revenue_basis, effective_from) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                businessId, providerId, percent, downtimeRateCents, bonusThreshold, bonusCents, guaranteePercent,
                revenueBasis, java.sql.Date.valueOf(from));
    }

    private static ResponseStatusException bad(String msg) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
    }
}
