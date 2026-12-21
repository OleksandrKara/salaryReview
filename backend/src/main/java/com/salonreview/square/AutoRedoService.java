package com.salonreview.square;

import com.salonreview.config.CurrentBusinessContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Puts a redo on the Redos page by itself, so managers do not have to. The trigger is a "Free Fix" booking that another master did for
 * a client, where the time the master reported in her journal is over an hour. The original service is the client's latest earlier
 * paid service with the original master (45 days back); without one nothing is recorded, because the amount would be a guess.
 */
@Service
public class AutoRedoService {

    private static final Logger log = LoggerFactory.getLogger(AutoRedoService.class);
    static final int LOOKBACK_DAYS = 45;
    static final String CREATED_BY_PREFIX = "auto:";

    private final QualityRegisterService quality;
    private final RedoService redos;
    private final SettlementPreviewService previews;
    private final CurrentBusinessContext businessContext;
    private final JdbcTemplate jdbc;

    public AutoRedoService(QualityRegisterService quality, RedoService redos, SettlementPreviewService previews,
                           CurrentBusinessContext businessContext, JdbcTemplate jdbc) {
        this.quality = quality;
        this.redos = redos;
        this.previews = previews;
        this.businessContext = businessContext;
        this.jdbc = jdbc;
    }

    /** Records every missing redo of the last 30 days for one business and returns how many were created. */
    public int recordMissing(long businessId) {
        int[] created = {0};
        businessContext.runAs(businessId, () -> {
            for (QualityRegisterService.AutoRedo a : quality.register(30).toRecord()) {
                Integer done = jdbc.queryForObject("SELECT count(*) FROM redo r JOIN providers p ON p.id = r.original_provider_id WHERE p.business_id = ? AND r.created_by = ?",
                        Integer.class, businessId, CREATED_BY_PREFIX + a.bookingId());
                if (done != null && done > 0) continue;
                Optional<Original> original = findOriginal(a);
                if (original.isEmpty()) {
                    log.warn("Auto redo: no original service found for booking {} (business {}), not recorded", a.bookingId(), businessId);
                    continue;
                }
                Original o = original.get();
                redos.create(new RedoService.CreateRequest(a.originalId(), a.redoId(), o.date(), a.redoDate(), o.amount(), o.service()), CREATED_BY_PREFIX + a.bookingId());
                created[0]++;
            }
        });
        return created[0];
    }

    record Original(LocalDate date, BigDecimal amount, String service) {}

    private Optional<Original> findOriginal(QualityRegisterService.AutoRedo a) {
        YearMonth ym = YearMonth.from(a.redoDate());
        LocalDate earliest = a.redoDate().minusDays(LOOKBACK_DAYS);
        return java.util.stream.Stream.of(ym, ym.minusMonths(1))
                .flatMap(m -> previews.providerDetail(m.getYear(), m.getMonthValue(), a.originalId()).services().stream())
                .filter(s -> a.customerId() != null && a.customerId().equals(s.customerId()) && s.date() != null)
                .filter(s -> s.gross() != null && s.gross().signum() > 0 && s.service() != null && !s.service().toLowerCase().contains("fix"))
                .map(s -> new Original(LocalDate.parse(s.date()), s.gross(), s.service()))
                .filter(o -> !o.date().isAfter(a.redoDate()) && !o.date().isBefore(earliest))
                .max(Comparator.comparing(Original::date));
    }
}
