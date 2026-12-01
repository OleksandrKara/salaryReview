package com.salonreview.signnow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.function.Supplier;

/**
 * Counts SignNow invites per business per calendar year (Pacific time) and protects the plan's
 * yearly allowance: warns from {@link #WARN_AT}, refuses new ones at {@link #BLOCK_AT}.
 * Every agreement signing link ({@link AgreementService}) is created through
 * {@link #createWithinLimit}; the test agreement is not counted (it is never signed).
 */
@Service
public class SignNowInviteUsageService {

    private static final Logger log = LoggerFactory.getLogger(SignNowInviteUsageService.class);
    private static final ZoneId ZONE = ZoneId.of("America/Los_Angeles");
    /** Becomes an owner setting later. */
    static final int WARN_AT = 200;
    /** Becomes an owner setting later. */
    static final int BLOCK_AT = 240;
    /** First key of the two-key advisory lock; the second is the business id. */
    private static final int LOCK_SPACE = 0x516E0;

    public record Usage(int year, int used, int warnAt, int blockAt, boolean warning, boolean blocked) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Autowired
    public SignNowInviteUsageService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this(jdbc, transactionManager, Clock.systemUTC());
    }

    SignNowInviteUsageService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, Clock clock) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
    }

    public Usage usage(Long businessId) {
        int year = LocalDate.now(clock.withZone(ZONE)).getYear();
        ZonedDateTime from = LocalDate.of(year, 1, 1).atStartOfDay(ZONE);
        Integer used = jdbc.queryForObject("""
                SELECT count(*) FROM signnow_invite_usage
                WHERE business_id = ? AND created_at >= ? AND created_at < ?
                """, Integer.class, businessId, Timestamp.from(from.toInstant()),
                Timestamp.from(from.plusYears(1).toInstant()));
        int n = used == null ? 0 : used;
        return new Usage(year, n, WARN_AT, BLOCK_AT, n >= WARN_AT, n >= BLOCK_AT);
    }

    /**
     * Runs {@code createInvite} (which returns the SignNow document id) only while the business is
     * under the limit, and records it. A per-business lock keeps parallel requests from slipping
     * past the limit; a failed creation records nothing. The record is committed on its own, so a
     * caller's later rollback cannot erase an invite SignNow has already counted.
     */
    public String createWithinLimit(Long businessId, Long leadId, Supplier<String> createInvite) {
        return tx.execute(status -> {
            jdbc.query("SELECT pg_advisory_xact_lock(?, ?)", rs -> { }, LOCK_SPACE, businessId.intValue());
            Usage before = usage(businessId);
            if (before.blocked()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "SignNow invite limit reached: "
                        + before.used() + " of " + BLOCK_AT + " used in " + before.year());
            }
            String documentId = createInvite.get();
            jdbc.update("INSERT INTO signnow_invite_usage (business_id, created_at, document_id, lead_id) VALUES (?, ?, ?, ?)",
                    businessId, Timestamp.from(clock.instant()), documentId, leadId);
            if (before.used() + 1 >= WARN_AT) {
                log.warn("SignNow invites for business {}: {} of {} used in {}",
                        businessId, before.used() + 1, BLOCK_AT, before.year());
            }
            return documentId;
        });
    }
}
