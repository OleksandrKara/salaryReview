package com.salonreview.square;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class RebookingDiscountOverageServiceTest {

    private final ObjectMapper json = new ObjectMapper();

    private int cents(String discounts) throws Exception {
        return RebookingDiscountOverageService.rebookingCents(json.readTree(discounts));
    }

    @Test
    void oneTicketDiscountIsTheAllowedAmount() throws Exception {
        assertThat(cents("[{\"name\":\"Same-Day Rebooking Auto-Discount\",\"appliedMoney\":10.00}]")).isEqualTo(1000);
    }

    @Test
    void discountOnEveryLineItemAddsUp() throws Exception {
        assertThat(cents("[{\"name\":\"Same-Day Rebooking Auto-Discount\",\"appliedMoney\":40.00}]")).isEqualTo(4000);
    }

    @Test
    void autoAndManualDiscountsAreAddedAndOtherDiscountsIgnored() throws Exception {
        assertThat(cents("[{\"name\":\"Same-Day Rebooking Auto-Discount\",\"appliedMoney\":10.00},"
                + "{\"name\":\"Same day rebooking discount\",\"appliedMoney\":10.00},{\"name\":\"VIP\",\"appliedMoney\":5.00}]"))
                .isEqualTo(2000);
        assertThat(cents("[{\"name\":\"Birthday\",\"appliedMoney\":15.00}]")).isZero();
        assertThat(RebookingDiscountOverageService.rebookingCents(null)).isZero();
    }

    @Test
    void messageNamesTheClientAndTheAmounts() {
        String text = RebookingDiscountOverageService.message(new RebookingDiscountOverageService.Candidate(
                1L, "o1", "Tatyana Dyachuk", Instant.parse("2026-11-21T03:08:11Z"), 4000, 1000));
        assertThat(text).contains("Tatyana Dyachuk").contains("$40.00 off, should be $10.00").contains("Nov 20, 7:08 PM");
        assertThat(RebookingDiscountOverageService.message(new RebookingDiscountOverageService.Candidate(
                1L, "o1", null, Instant.parse("2026-11-21T03:08:11Z"), 2000, 1000))).startsWith("⚠️").contains("A client");
    }
}
