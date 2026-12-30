package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.timecards.TimecardTypes.AppointmentStatus;
import com.salonreview.timecards.TimecardTypes.DayTimecard;
import com.salonreview.timecards.TimecardTypes.DraftAppointment;
import com.salonreview.timecards.TimecardTypes.FindingCode;
import com.salonreview.timecards.TimecardTypes.TimeSpan;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class OutsideAppointmentsTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 7);
    private static final Instant NINE = Instant.parse("2026-12-07T17:00:00Z");

    private static Instant at(int minutes) {
        return NINE.plusSeconds(minutes * 60L);
    }

    private static DraftAppointment appt(int from, int to, AppointmentStatus status) {
        return new DraftAppointment(new TimeSpan(at(from), at(to)), status);
    }

    private static DayTimecard card(int from, int to) {
        return new DayTimecard(new TimeSpan(at(from), at(to)), List.of());
    }

    @Test
    void tenMinutesOfSetupAndCleanupIsNotFlagged() {
        var f = OutsideAppointments.check(DAY, List.of(card(-10, 130)), List.of(appt(0, 120, AppointmentStatus.ACCEPTED)));
        assertThat(f).isEmpty();
    }

    @Test
    void longTimeBeforeTheFirstAppointmentIsFlagged() {
        var f = OutsideAppointments.check(DAY, List.of(card(-45, 125)), List.of(appt(0, 120, AppointmentStatus.ACCEPTED)));
        assertThat(f).isPresent();
        assertThat(f.get().code()).isEqualTo(FindingCode.TIME_OUTSIDE_APPOINTMENTS);
        assertThat(f.get().minutes()).isEqualTo(45);
        assertThat(f.get().message()).contains("45 min before the first appointment");
    }

    @Test
    void longTimeAfterTheLastAppointmentIsFlaggedAndBothSidesAreNamed() {
        var f = OutsideAppointments.check(DAY, List.of(card(-30, 180)), List.of(appt(0, 120, AppointmentStatus.ACCEPTED)));
        assertThat(f).isPresent();
        assertThat(f.get().message()).contains("30 min before").contains("60 min after");
    }

    @Test
    void cancelledAppointmentsAndEmptyDaysAreIgnored() {
        assertThat(OutsideAppointments.check(DAY, List.of(card(-60, 200)), List.of(appt(0, 120, AppointmentStatus.CANCELLED)))).isEmpty();
        assertThat(OutsideAppointments.check(DAY, List.of(), List.of(appt(0, 120, AppointmentStatus.ACCEPTED)))).isEmpty();
    }
}
