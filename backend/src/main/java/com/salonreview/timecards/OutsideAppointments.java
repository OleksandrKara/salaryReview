package com.salonreview.timecards;

import com.salonreview.timecards.TimecardTypes.AppointmentStatus;
import com.salonreview.timecards.TimecardTypes.DayTimecard;
import com.salonreview.timecards.TimecardTypes.DraftAppointment;
import com.salonreview.timecards.TimecardTypes.Finding;
import com.salonreview.timecards.TimecardTypes.FindingCode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Flags a day where the entered work time starts or ends well outside the booked appointments, so the approver looks
 * at the reason before approving. Setup and cleanup of a few minutes is normal; more than the threshold is a question.
 */
final class OutsideAppointments {

    static final int THRESHOLD_MINUTES = 20;

    private OutsideAppointments() {}

    static Optional<Finding> check(LocalDate date, List<DayTimecard> cards, List<DraftAppointment> appointments) {
        List<DraftAppointment> worked = appointments.stream().filter(a -> a.status() != AppointmentStatus.CANCELLED).toList();
        if (cards.isEmpty() || worked.isEmpty()) return Optional.empty();
        Instant cardStart = cards.stream().map(c -> c.span().start()).min(Instant::compareTo).orElseThrow();
        Instant cardEnd = cards.stream().map(c -> c.span().end()).max(Instant::compareTo).orElseThrow();
        Instant apptStart = worked.stream().map(a -> a.span().start()).min(Instant::compareTo).orElseThrow();
        Instant apptEnd = worked.stream().map(a -> a.span().end()).max(Instant::compareTo).orElseThrow();
        long before = Math.max(0, Duration.between(cardStart, apptStart).toMinutes());
        long after = Math.max(0, Duration.between(apptEnd, cardEnd).toMinutes());
        if (before <= THRESHOLD_MINUTES && after <= THRESHOLD_MINUTES) return Optional.empty();
        StringBuilder m = new StringBuilder("Entered time is outside the booked appointments: ");
        if (before > THRESHOLD_MINUTES) m.append(before).append(" min before the first appointment");
        if (before > THRESHOLD_MINUTES && after > THRESHOLD_MINUTES) m.append(" and ");
        if (after > THRESHOLD_MINUTES) m.append(after).append(" min after the last appointment");
        m.append(". Check the reason before approving.");
        String msg = m.toString();
        return Optional.of(new Finding(FindingCode.TIME_OUTSIDE_APPOINTMENTS, date, Math.max(before, after), msg, msg));
    }
}
