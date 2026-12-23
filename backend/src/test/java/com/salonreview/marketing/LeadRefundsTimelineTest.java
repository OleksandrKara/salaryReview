package com.salonreview.marketing;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class LeadRefundsTimelineTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LeadFollowUpService leads;
    @Autowired private CurrentBusinessContext ctx;

    @Test
    @DisplayName("a Square refund to the lead's customer is in the lead detail, a refund to someone else is not")
    void refundsAppearOnTheLeadCard() {
        long b = businesses.save(Business.builder().name("LR").shortCode("lr-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
        long id = jdbc.queryForObject("""
                INSERT INTO lead_intake (business_id, channel, source, phone_number, outcome, status, created_at, name, square_customer_id)
                VALUES (?, 'Form', 'test', '+15550000777', 'CREATED', 'BOOKED', ?, 'Joy', 'CUST-JOY') RETURNING id
                """, Long.class, b, Timestamp.from(Instant.parse("2026-12-18T16:54:00Z")));
        jdbc.update("INSERT INTO square_refund (business_id, square_refund_id, square_customer_id, amount_cents, status, reason, refunded_at, decision) VALUES (?, 'R1', 'CUST-JOY', 2500, 'PENDING', 'Canceled order', ?, 'DEPOSIT_RETURN')",
                b, Timestamp.from(Instant.parse("2026-12-23T16:53:00Z")));
        jdbc.update("INSERT INTO square_refund (business_id, square_refund_id, square_customer_id, amount_cents, status, refunded_at) VALUES (?, 'R2', 'CUST-OTHER', 9900, 'COMPLETED', ?)",
                b, Timestamp.from(Instant.parse("2026-12-23T17:00:00Z")));
        var detail = ctx.runAsAndGet(b, () -> leads.detail(id));
        assertThat(detail.refunds()).hasSize(1);
        assertThat(detail.refunds().get(0).amount()).isEqualByComparingTo("25.00");
        assertThat(detail.refunds().get(0).reason()).isEqualTo("Canceled order");
        assertThat(detail.refunds().get(0).note()).isEqualTo("DEPOSIT_RETURN");
    }
}
