package com.salonreview.signnow;

import com.salonreview.domain.Business;
import com.salonreview.domain.SignNowConnection;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.repo.SignNowConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real Postgres: invite limit and entity mapping with the row lock.
 * Not transactional (the limit commits on its own), so it deletes what it creates. */
@SpringBootTest
class SignNowDatabaseTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private SignNowConnectionRepository connections;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private long b;

    @BeforeEach
    void setUp() {
        b = businesses.save(Business.builder().name("SignNow").shortCode("sn-" + System.nanoTime())
                .timezone("America/Los_Angeles").active(true).build()).getId();
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM signnow_invite_usage WHERE business_id = ?", b);
        jdbc.update("DELETE FROM signnow_connection WHERE business_id = ?", b);
        jdbc.update("DELETE FROM business WHERE id = ?", b);
    }

    private SignNowInviteUsageService usageAt(String instant) {
        return new SignNowInviteUsageService(jdbc, transactionManager,
                Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    private void seed(int count, String createdAt) {
        jdbc.update("INSERT INTO signnow_invite_usage (business_id, created_at, document_id) "
                + "SELECT ?, ?::timestamptz, 'seed-' || g FROM generate_series(1, ?) g", b, createdAt, count);
    }

    @Test
    @DisplayName("warns from 200, blocks at 240, creator is not called once blocked")
    void warnAndBlock() {
        SignNowInviteUsageService service = usageAt("2026-06-15T12:00:00Z");
        seed(199, "2026-03-01T12:00:00Z");
        assertThat(service.usage(b).warning()).isFalse();

        assertThat(service.createWithinLimit(b, 7L, () -> "doc-200")).isEqualTo("doc-200");
        assertThat(service.usage(b).used()).isEqualTo(200);
        assertThat(service.usage(b).warning()).isTrue();
        assertThat(service.usage(b).blocked()).isFalse();

        seed(39, "2026-04-01T12:00:00Z");
        assertThat(service.createWithinLimit(b, null, () -> "doc-240")).isEqualTo("doc-240");
        assertThat(service.usage(b).blocked()).isTrue();

        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> service.createWithinLimit(b, null, () -> "doc-" + calls.incrementAndGet()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("limit reached");
        assertThat(calls).hasValue(0);
        assertThat(service.usage(b).used()).isEqualTo(240);
    }

    @Test
    @DisplayName("counts the Pacific calendar year of this business only")
    void calendarYear() {
        seed(3, "2026-01-01T07:59:59Z"); // still 2025 in Los Angeles
        seed(2, "2026-01-01T08:00:00Z");
        seed(4, "2027-01-01T08:00:00Z");

        assertThat(usageAt("2026-06-15T12:00:00Z").usage(b).used()).isEqualTo(2);
        assertThat(usageAt("2027-01-01T07:00:00Z").usage(b).year()).isEqualTo(2026);
        assertThat(usageAt("2027-02-01T12:00:00Z").usage(b).used()).isEqualTo(4);
        assertThat(usageAt("2026-06-15T12:00:00Z").usage(b + 1_000_000).used()).isZero();
    }

    @Test
    @DisplayName("a failed creation records nothing; a caller's rollback keeps a recorded invite")
    void recording() {
        SignNowInviteUsageService service = usageAt("2026-06-15T12:00:00Z");

        assertThatThrownBy(() -> service.createWithinLimit(b, null, () -> {
            throw new SignNowException(500, "down");
        })).isInstanceOf(SignNowException.class);
        assertThat(service.usage(b).used()).isZero();

        new TransactionTemplate(transactionManager).executeWithoutResult(outer -> {
            service.createWithinLimit(b, null, () -> "doc-1");
            outer.setRollbackOnly();
        });
        assertThat(service.usage(b).used()).isEqualTo(1);
    }

    @Test
    @DisplayName("connection row maps to the table, defaults to sandbox and can be locked")
    void connectionMapping() {
        connections.save(SignNowConnection.builder().businessId(b).clientId("id").build());

        new TransactionTemplate(transactionManager).executeWithoutResult(s ->
                assertThat(connections.findForUpdate(b)).get()
                        .extracting(SignNowConnection::getEnvironment).isEqualTo(SignNowEnvironment.SANDBOX));
    }
}
