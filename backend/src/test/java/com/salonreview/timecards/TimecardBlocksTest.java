package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.timecards.TimecardBlocks.Block;
import com.salonreview.timecards.TimecardBlocks.Saved;
import com.salonreview.timecards.TimecardBlocks.Source;
import com.salonreview.timecards.TimecardTypes.AppointmentStatus;
import com.salonreview.timecards.TimecardTypes.BreakKind;
import com.salonreview.timecards.TimecardTypes.DayTimecard;
import com.salonreview.timecards.TimecardTypes.TimeSpan;
import com.salonreview.timecards.TimecardTypes.TimecardBreak;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TimecardBlocksTest {

    private static final CaWageRules RULES = CaWageRules.defaults();
    private static final LocalDate D = LocalDate.of(2026, 12, 8);

    private static Instant at(String hhmm) {
        return LocalDateTime.of(D, LocalTime.parse(hhmm)).atZone(RULES.zone()).toInstant();
    }

    private static Source appt(String key, String a, String b, AppointmentStatus status) {
        return new Source(key, new TimeSpan(at(a), at(b)), status, null, List.of());
    }

    private static Source ok(String key, String a, String b) {
        return appt(key, a, b, AppointmentStatus.ACCEPTED);
    }

    private static Block block(String key, String a, String b) {
        return new Block(key, at(a), at(b), TimecardBlocks.APPOINTMENT, null, null);
    }

    private static List<String> times(List<Block> blocks) {
        java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("HH:mm");
        return blocks.stream().map(b -> b.key() + " " + f.format(b.start().atZone(RULES.zone())) + "-"
                + f.format(b.end().atZone(RULES.zone()))).toList();
    }

    @Test
    @DisplayName("December 8: one block per appointment, exactly the Square times")
    void oneBlockPerAppointment() {
        List<Block> d = TimecardBlocks.draft(List.of(ok("a", "09:00", "13:00"), ok("b", "13:30", "16:00"),
                ok("c", "16:30", "19:00")), RULES);
        assertThat(times(d)).containsExactly("a 09:00-13:00", "b 13:30-16:00", "c 16:30-19:00");
        assertThat(TimecardBlocks.toCards(d)).containsExactly(new DayTimecard(new TimeSpan(at("09:00"), at("19:00")), List.of(
                new TimecardBreak(new TimeSpan(at("13:00"), at("13:30")), BreakKind.UNPAID),
                new TimecardBreak(new TimeSpan(at("16:00"), at("16:30")), BreakKind.UNPAID))));
    }

    @Test
    @DisplayName("back-to-back appointments stay as they are; the pause between blocks is unpaid")
    void backToBackAndGap() {
        assertThat(times(TimecardBlocks.draft(List.of(ok("a", "10:00", "11:00"), ok("b", "11:00", "12:00")), RULES)))
                .containsExactly("a 10:00-11:00", "b 11:00-12:00");
        List<DayTimecard> cards = TimecardBlocks.toCards(TimecardBlocks.draft(
                List.of(ok("a", "10:00", "11:00"), ok("b", "14:00", "15:00")), RULES));
        assertThat(cards.get(0).breaks()).containsExactly(
                new TimecardBreak(new TimeSpan(at("11:00"), at("14:00")), BreakKind.UNPAID));
    }

    @Test
    @DisplayName("no-show credits 30 minutes, cancelled is unpaid, a double booking is paid once")
    void noShowCancelledDoubleBooked() {
        assertThat(times(TimecardBlocks.draft(List.of(appt("a", "10:00", "11:00", AppointmentStatus.NO_SHOW),
                appt("b", "13:00", "14:00", AppointmentStatus.CANCELLED)), RULES))).containsExactly("a 10:00-10:30");
        assertThat(times(TimecardBlocks.draft(List.of(ok("a", "10:00", "13:00"), ok("b", "11:00", "12:00")), RULES)))
                .containsExactly("a 10:00-13:00");
    }

    @Test
    @DisplayName("a saved day keeps its times, gains new appointments and does not bring removed ones back")
    void merge() {
        List<Block> draft = TimecardBlocks.draft(List.of(ok("a", "09:00", "11:00"), ok("b", "13:00", "14:00"),
                ok("c", "16:00", "17:00")), RULES);
        Saved saved = new Saved(List.of(block("a", "08:45", "10:45")), List.of("b"));
        assertThat(times(TimecardBlocks.merge(saved, draft))).containsExactly("a 08:45-10:45", "c 16:00-17:00");
        Saved overrun = new Saved(List.of(block("a", "08:45", "16:00")), List.of("b"));
        assertThat(times(TimecardBlocks.merge(overrun, draft))).containsExactly("a 08:45-16:00", "c 16:00-17:00");
    }

    @Test
    @DisplayName("recorded timecards split at unpaid breaks and keep the same paid total")
    void fromRecordedCards() {
        DayTimecard card = new DayTimecard(new TimeSpan(at("08:45"), at("19:15")), List.of(
                new TimecardBreak(new TimeSpan(at("10:45"), at("13:15")), BreakKind.UNPAID),
                new TimecardBreak(new TimeSpan(at("15:00"), at("15:10")), BreakKind.PAID_REST)));
        List<Block> draft = TimecardBlocks.draft(List.of(ok("a", "09:00", "13:00"), ok("b", "13:30", "16:00"),
                ok("c", "16:30", "19:00")), RULES);
        assertThat(times(TimecardBlocks.fromCards(List.of(card), draft)))
                .containsExactly("a 08:45-10:45", "b 13:15-16:00", "c 16:00-19:15");
        assertThat(times(TimecardBlocks.fromCards(List.of(card), List.of())))
                .containsExactly("recorded-0 08:45-10:45", "recorded-1 13:15-19:15");
    }

    @Test
    void validation() {
        java.time.ZoneId z = RULES.zone();
        assertThat(TimecardBlocks.problem(List.of(block("a", "08:45", "10:45"), block("b", "10:45", "12:00")),
                D, z, null, null)).isNull();
        assertThat(TimecardBlocks.problem(List.of(block("a", "08:45", "10:45"), block("b", "10:30", "12:00")),
                D, z, null, null)).contains("overlap");
        assertThat(TimecardBlocks.problem(List.of(block("a", "08:45", "08:45")), D, z, null, null)).contains("after start");
        assertThat(TimecardBlocks.problem(List.of(block("a", "04:00", "23:00")), D, z, null, null)).contains("16 hours");
        assertThat(TimecardBlocks.problem(List.of(block("a", "08:00", "09:00")), D.plusDays(1), z, null, null))
                .contains("selected day");
        assertThat(TimecardBlocks.problem(List.of(block("a", "15:00", "16:00")), D, z, at("14:00"), at("14:15")))
                .contains("not started");
        assertThat(TimecardBlocks.problem(List.of(block("a", "13:00", "16:00")), D, z, at("14:00"), at("14:15")))
                .contains("future");
    }

    @Test
    void storedFormRoundTrips() {
        Saved s = new Saved(List.of(new Block("a", at("08:45"), at("10:45"), TimecardBlocks.CUSTOM, "Cleaning", "Ann B")),
                List.of("b"));
        assertThat(TimecardBlocks.parse(TimecardBlocks.json(s))).isEqualTo(s);
    }
}
