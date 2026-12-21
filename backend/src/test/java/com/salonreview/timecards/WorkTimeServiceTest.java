package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class WorkTimeServiceTest {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private WorkTimeService service;
    @Autowired private CurrentBusinessContext ctx;

    @Test
    @DisplayName("the main service gives the kind, add-ons are counted, two main services or four hands are skipped")
    void classifies() {
        assertThat(WorkTimeService.classify("Russian Gel-Overlay Manicure;Chrome or cat eye effect;Design").kind()).isEqualTo("MANICURE");
        assertThat(WorkTimeService.classify("Russian Gel-Overlay Manicure;Chrome or cat eye effect;Design").addOns()).isEqualTo(2);
        assertThat(WorkTimeService.classify("Russian Gel-Overlay Manicure").addOns()).isZero();
        assertThat(WorkTimeService.classify("Regular Pedicure Gel-Overlay (Dry)").kind()).isEqualTo("PEDICURE");
        assertThat(WorkTimeService.classify("Manicure (No Polish)").kind()).isEqualTo("MANICURE_NO_POLISH");
        assertThat(WorkTimeService.classify("European Express Manicure").kind()).isEqualTo("EXPRESS");
        assertThat(WorkTimeService.classify("Japanese manicure Deluxe (with massage & spa hand care)").kind()).isEqualTo("JAPANESE");
        assertThat(WorkTimeService.classify("Gel Nail Extension;Design").kind()).isEqualTo("EXTENSION");
        assertThat(WorkTimeService.classify("Men’s Regular Manicure (No Polish)").kind()).isEqualTo("MENS_MANICURE");
        assertThat(WorkTimeService.classify("Russian Gel-Overlay Manicure;Russian Gel-Overlay Pedicure")).isNull();
        assertThat(WorkTimeService.classify("4 Hands - Manicure")).isNull();
        assertThat(WorkTimeService.classify("Cancelation Policy")).isNull();
        assertThat(WorkTimeService.classify(null)).isNull();
    }

    @Test
    @DisplayName("unpaid breaks are summed, paid rests are not")
    void breaks() {
        String json = "[{\"start_at\":\"2026-10-10T16:45:00-07:00\",\"end_at\":\"2026-10-10T17:45:00-07:00\",\"is_paid\":false},"
                + "{\"start_at\":\"2026-10-10T14:45:00-07:00\",\"end_at\":\"2026-10-10T14:55:00-07:00\",\"is_paid\":true}]";
        assertThat(WorkTimeService.unpaidBreakMinutes(json)).isEqualTo(60);
        assertThat(WorkTimeService.unpaidBreakMinutes("[]")).isZero();
    }

    @Test
    @DisplayName("prep and cleanup come from the timecard against the first and last appointment; speed from the checkout")
    void minesAMaster() {
        long b = businesses.saveAndFlush(Business.builder().name("WT").shortCode("wt-" + UUID.randomUUID()).timezone("America/Los_Angeles").active(true).build()).getId();
        long p = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('Yana K', 'Yana K', ?, 'W2') RETURNING id", Long.class, b);
        jdbc.update("INSERT INTO provider_square_member (provider_id, square_team_member_id) VALUES (?, 'TM-Y')", p);
        jdbc.update("INSERT INTO square_customer (business_id, square_customer_id, given_name, family_name) VALUES (?, 'C1', 'A', 'B')", b);
        LocalDate day = LocalDate.now(LA).minusDays(2);
        Instant open = day.atTime(10, 0).atZone(LA).toInstant();       // clocked in at 10:00
        Instant start = day.atTime(10, 20).atZone(LA).toInstant();     // first appointment 10:20 -> prep 20
        Instant end = start.plusSeconds(120 * 60);                     // booked 120 minutes
        Instant clockOut = end.plusSeconds(5 * 60);                    // cleanup 5
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, appointment_segments_json) VALUES (?, 'B1', 'C1', 'ACCEPTED', ?, ?::jsonb)",
                b, Timestamp.from(start), "[{\"teamMemberId\":\"TM-Y\",\"durationMinutes\":120,\"serviceVariationId\":\"V\"}]");
        jdbc.update("INSERT INTO square_order (business_id, square_order_id, square_customer_id, state, closed_at, line_items_json) VALUES (?, 'O1', 'C1', 'COMPLETED', ?, ?::jsonb)",
                b, Timestamp.from(start.plusSeconds(90 * 60)), "[{\"name\":\"Russian Gel-Overlay Manicure\"}]");
        jdbc.update("INSERT INTO square_timecard_mirror (business_id, square_timecard_id, provider_id, work_date, start_at, end_at, timezone, status, breaks_json) VALUES (?, 'T1', ?, ?, ?, ?, 'America/Los_Angeles', 'CLOSED', '[]')",
                b, p, java.sql.Date.valueOf(day), Timestamp.from(open), Timestamp.from(clockOut));
        AtomicReference<WorkTimeService.Mine> out = new AtomicReference<>();
        ctx.runAs(b, () -> out.set(service.mine(p, day.getYear(), day.getMonthValue())));
        WorkTimeService.Mine m = out.get();
        assertThat(m.w2()).isTrue();
        assertThat(m.days()).hasSize(1);
        assertThat(m.days().get(0).prepMin()).isEqualTo(20);
        assertThat(m.days().get(0).cleanupMin()).isEqualTo(5);
        // the stats are for the requested month; the day may fall in the previous month on the 1st or 2nd
        List<WorkTimeService.MonthStats> hist = m.history();
        WorkTimeService.Stats s = hist.stream().filter(x -> x.year() == day.getYear() && x.month() == day.getMonthValue()).findFirst().orElseThrow().stats();
        assertThat(s.avgPrepMin()).isEqualTo(20.0);
        assertThat(s.avgCleanupMin()).isEqualTo(5.0);
        assertThat(s.speedIndex()).isEqualTo(0.75);
        assertThat(s.avgProcedureMin()).isEqualTo(90.0);
        assertThat(s.procedures()).isEqualTo(1);
        assertThat(s.manicure().n()).isEqualTo(1);
        assertThat(s.manicure().avgMin()).isEqualTo(90.0);
        assertThat(s.manicure().cleanAvgMin()).isEqualTo(90.0);
        assertThat(m.last12().manicure().n()).isEqualTo(1);
        // paid 145 min (10:00 to 12:25 clocked), one appointment worked 90 min: 55 min of overhead land on it
        assertThat(s.manicure().allInAvgMin()).isEqualTo(145.0);
    }
}
