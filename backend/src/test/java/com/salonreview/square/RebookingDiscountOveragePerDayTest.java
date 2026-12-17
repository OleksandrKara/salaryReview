package com.salonreview.square;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.domain.Business;
import com.salonreview.domain.BusinessPromoConfig;
import com.salonreview.repo.BusinessPromoConfigRepository;
import com.salonreview.repo.BusinessRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** The $10 is once per client per day: a manicure ticket and a pedicure ticket the same day share it. */
@SpringBootTest
@Transactional
class RebookingDiscountOveragePerDayTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private BusinessPromoConfigRepository promos;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RebookingDiscountOverageService service;
    private long b;

    @BeforeEach
    void fixture() {
        b = businesses.saveAndFlush(Business.builder().name("Overage day test").shortCode("odt-" + UUID.randomUUID())
                .timezone("America/Los_Angeles").active(true).build()).getId();
        promos.saveAndFlush(BusinessPromoConfig.builder().businessId(b).promoCode("REBOOK10").discountCents(1000).minSpendCents(9900).build());
    }

    private void order(String id, String customer, long minutesAgo, String discounts) {
        Instant closed = Instant.now().minusSeconds(minutesAgo * 60);
        jdbc.update("INSERT INTO square_order (business_id, square_order_id, square_customer_id, state, closed_at, created_at, discounts_json) "
                + "VALUES (?, ?, ?, 'COMPLETED', ?, ?, ?::jsonb)", b, id, customer, Timestamp.from(closed), Timestamp.from(closed), discounts);
    }

    private static final String TEN = "[{\"name\":\"Same-Day Rebooking Auto-Discount\",\"appliedMoney\":10.00}]";

    @Test
    @DisplayName("$10 on a manicure ticket and $10 on the pedicure ticket the same day: the second is flagged with the day's $20")
    void secondTicketOfTheDayIsFlagged() {
        order("MANI", "C1", 20, TEN);
        order("PEDI", "C1", 5, TEN);
        var found = service.candidates().stream().filter(c -> c.businessId() == b).toList();
        assertThat(found).hasSize(1);
        assertThat(found.get(0).orderId()).isEqualTo("PEDI");
        assertThat(found.get(0).appliedCents()).isEqualTo(2000);
        assertThat(found.get(0).allowedCents()).isEqualTo(1000);
    }

    @Test
    @DisplayName("one $10 ticket, or $10 each for two different clients, is fine")
    void nothingToFlag() {
        order("A", "C1", 20, TEN);
        order("B", "C2", 5, TEN);
        assertThat(service.candidates().stream().filter(c -> c.businessId() == b)).isEmpty();
    }
}
