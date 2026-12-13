package com.salonreview.deposit;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.deposit.DepositReminderPlan.Kind;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DepositReminderPlanTest {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    /** The visit: Monday Dec 28, 2:00 PM Pacific. */
    private static final Instant VISIT = at(28, 14, 0);

    private static Instant at(int day, int hour, int minute) {
        return LocalDateTime.of(2026, 12, day, hour, minute).atZone(LA).toInstant();
    }

    private static List<Kind> due(Instant created, Instant now, boolean sent3, boolean sent1) {
        return DepositReminderPlan.due(created, VISIT, now, sent3, sent1);
    }

    @Test
    @DisplayName("an invoice made 8 days ahead: three days before at 9:00, then one day before at 9:00, once each")
    void earlyInvoiceGetsBoth() {
        Instant created = at(20, 11, 0);
        assertThat(due(created, at(25, 8, 59), false, false)).isEmpty();
        assertThat(due(created, at(25, 9, 0), false, false)).containsExactly(Kind.THREE_DAYS);
        assertThat(due(created, at(25, 15, 0), true, false)).isEmpty();
        assertThat(due(created, at(27, 8, 59), true, false)).isEmpty();
        assertThat(due(created, at(27, 9, 0), true, false)).containsExactly(Kind.ONE_DAY);
        assertThat(due(created, at(27, 12, 0), true, true)).isEmpty();
        assertThat(due(created, at(28, 14, 0), true, false)).isEmpty(); // the visit has started
    }

    @Test
    @DisplayName("less than five days ahead: no three day reminder, only the one the day before")
    void lateInvoiceGetsOne() {
        Instant created = at(24, 10, 0); // 4 days and 4 hours before
        assertThat(DepositReminderPlan.hasThreeDayReminder(created, VISIT)).isFalse();
        assertThat(due(created, at(25, 9, 0), false, false)).isEmpty();
        assertThat(due(created, at(27, 9, 0), false, false)).containsExactly(Kind.ONE_DAY);
    }

    @Test
    @DisplayName("exactly five days ahead still counts as early")
    void fiveDaysIsEarly() {
        assertThat(DepositReminderPlan.hasThreeDayReminder(at(23, 14, 0), VISIT)).isTrue();
        assertThat(DepositReminderPlan.hasThreeDayReminder(at(23, 14, 1), VISIT)).isFalse();
    }

    @Test
    @DisplayName("an invoice made after the day-before 9:00 gets nothing")
    void tooLateGetsNothing() {
        Instant created = at(27, 15, 0);
        assertThat(due(created, at(27, 16, 0), false, false)).isEmpty();
        assertThat(due(created, at(28, 9, 0), false, false)).isEmpty();
    }

    @Test
    @DisplayName("a missed three day reminder is not sent late, but the day before one still is")
    void missedThreeDayIsSkipped() {
        Instant created = at(20, 11, 0);
        assertThat(due(created, at(26, 10, 0), false, false)).isEmpty(); // two days before
        assertThat(due(created, at(27, 9, 5), false, false)).containsExactly(Kind.ONE_DAY);
    }

    @Test
    @DisplayName("the reminder dates are counted from the visit's Pacific day")
    void dates() {
        assertThat(DepositReminderPlan.threeDaysBefore(VISIT)).isEqualTo(at(25, 9, 0));
        assertThat(DepositReminderPlan.oneDayBefore(VISIT)).isEqualTo(at(27, 9, 0));
        assertThat(due(null, at(27, 9, 0), false, false)).isEmpty();
    }
}
