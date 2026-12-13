package com.salonreview.deposit;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * When the managers are told that a deposit is still unpaid. Pure rules, no I/O.
 *
 * <p>Reminders are counted back from the visit, at 9:00 Pacific: three days before and one day before. The three day
 * one only exists for an invoice made at least five days before the visit; a later invoice gets only the one the day
 * before, and an invoice made after that day's 9:00 gets none (it would be a reminder to chase something sent hours
 * ago). The three day reminder is only sent on its own day. Nothing is sent once the visit has started or a reminder
 * was already sent.
 */
public final class DepositReminderPlan {

    public enum Kind { THREE_DAYS, ONE_DAY }

    static final ZoneId ZONE = ZoneId.of("America/Los_Angeles");
    static final int HOUR = 9;
    static final Duration EARLY_INVOICE = Duration.ofDays(5);

    private DepositReminderPlan() {}

    static Instant at9(LocalDate day) {
        return day.atTime(HOUR, 0).atZone(ZONE).toInstant();
    }

    public static Instant threeDaysBefore(Instant appointment) {
        return at9(appointment.atZone(ZONE).toLocalDate().minusDays(3));
    }

    public static Instant oneDayBefore(Instant appointment) {
        return at9(appointment.atZone(ZONE).toLocalDate().minusDays(1));
    }

    /** Whether this invoice gets the three days before reminder at all. */
    public static boolean hasThreeDayReminder(Instant invoiceCreated, Instant appointment) {
        return !invoiceCreated.isAfter(appointment.minus(EARLY_INVOICE));
    }

    /** The reminders to send right now (usually none, at most one). */
    public static List<Kind> due(Instant invoiceCreated, Instant appointment, Instant now, boolean sent3, boolean sent1) {
        List<Kind> out = new ArrayList<>();
        if (invoiceCreated == null || appointment == null || !now.isBefore(appointment)) return out;
        Instant r3 = threeDaysBefore(appointment);
        Instant r1 = oneDayBefore(appointment);
        if (!sent1 && !now.isBefore(r1)) {
            if (invoiceCreated.isBefore(r1)) out.add(Kind.ONE_DAY);
        } else if (!sent3 && !sent1 && !now.isBefore(r3) && now.isBefore(r3.plus(Duration.ofDays(1))) && hasThreeDayReminder(invoiceCreated, appointment)) {
            out.add(Kind.THREE_DAYS);
        }
        return out;
    }
}
