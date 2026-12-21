package com.salonreview.square;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** Free fixes are read from the Fix service bookings, whose work they fix comes from the note or the previous visit. */
@SpringBootTest
@Transactional
class QualityRegisterServiceTest {

    private static final String FIX = "FIXVAR";
    private static final String MAIN = "MAINVAR";

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private QualityRegisterService service;
    @Autowired private CurrentBusinessContext ctx;
    private long b;
    private long lesya, bayan, tatiana;

    private long provider(String name, String member) {
        long id = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES (?, ?, ?, '1099') RETURNING id", Long.class, name, name, b);
        jdbc.update("INSERT INTO provider_square_member (provider_id, square_team_member_id) VALUES (?, ?)", id, member);
        return id;
    }

    private void booking(String id, long daysAgo, String customer, String member, String variation, String status, String note) {
        Instant start = Instant.now().minusSeconds(daysAgo * 86400 + 3600);
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)",
                b, id, customer, status, Timestamp.from(start), note, "[{\"teamMemberId\":\"" + member + "\",\"durationMinutes\":30,\"serviceVariationId\":\"" + variation + "\"}]");
    }

    @BeforeEach
    void fixture() {
        b = businesses.saveAndFlush(Business.builder().name("Quality test").shortCode("qt-" + UUID.randomUUID()).timezone("America/Los_Angeles").active(true).build()).getId();
        jdbc.update("INSERT INTO fix_service_variation (business_id, square_variation_id, label) VALUES (?, ?, 'Fix (before 14 days)')", b, FIX);
        lesya = provider("Lesya Petrova", "TM-L");
        bayan = provider("Bayan Dandiyeva", "TM-B");
        tatiana = provider("Tatiana Nazirova", "TM-T");
        for (String c : new String[]{"C1", "C2", "C3", "C4"}) jdbc.update("INSERT INTO square_customer (business_id, square_customer_id, given_name, family_name) VALUES (?, ?, ?, 'Test')", b, c, "Client" + c);
    }

    private QualityRegisterService.Register run() {
        AtomicReference<QualityRegisterService.Register> out = new AtomicReference<>();
        ctx.runAs(b, () -> out.set(service.register(90)));
        return out.get();
    }

    @Test
    @DisplayName("an author variation names whose work it is; the old fix service falls back to the client's previous visit; notes are ignored")
    void fixesAreAttributed() {
        jdbc.update("INSERT INTO fix_service_variation (business_id, square_variation_id, label, provider_id) VALUES (?, 'FIXBAYAN', 'Free Fix: Bayan', ?)", b, bayan);
        booking("M1", 10, "C1", "TM-L", MAIN, "ACCEPTED", null);                    // Lesya's visit
        booking("F1", 3, "C1", "TM-L", FIX, "ACCEPTED", null);                       // old service: her own fix by the previous visit
        booking("F2", 5, "C2", "TM-L", "FIXBAYAN", "ACCEPTED", "fix after Lesya");  // the variation says Bayan, the note is ignored
        booking("F3", 4, "C3", "TM-B", FIX, "ACCEPTED", null);                       // old service, nothing to tie it to
        var reg = run();
        assertThat(reg.fixes()).hasSize(3);
        var f1 = reg.fixes().stream().filter(f -> f.bookingId().equals("F1")).findFirst().orElseThrow();
        assertThat(f1.originalMaster()).isEqualTo("Lesya Petrova");
        assertThat(f1.needsAttention()).isFalse();
        var f2 = reg.fixes().stream().filter(f -> f.bookingId().equals("F2")).findFirst().orElseThrow();
        assertThat(f2.fixer()).isEqualTo("Lesya Petrova");
        assertThat(f2.originalMaster()).isEqualTo("Bayan Dandiyeva");
        assertThat(f2.needsAttention()).isFalse();
        assertThat(reg.fixes().stream().filter(f -> f.bookingId().equals("F3")).findFirst().orElseThrow().needsAttention()).isTrue();
        var bayanRow = reg.summary().stream().filter(r -> r.name().equals("Bayan Dandiyeva")).findFirst().orElseThrow();
        assertThat(bayanRow.fixesOfOwnWork()).isEqualTo(1);
    }

    @Test
    @DisplayName("a booking note that says redo is not a redo: only the Free Fix time decides")
    void notesAreIgnored() {
        booking("R1", 6, "C4", "TM-T", MAIN, "ACCEPTED", "Redo after Olesya Russian gel overlay manicure");
        var reg = run();
        assertThat(reg.redoNotes()).isEmpty();
        assertThat(reg.fixes()).isEmpty();
    }

    @Test
    @DisplayName("a Free Fix of more than 60 minutes is a redo by time: it names the original master and is flagged until it is on the Redos page")
    void longFixIsARedo() {
        jdbc.update("INSERT INTO fix_service_variation (business_id, square_variation_id, label, provider_id) VALUES (?, 'FIXLESYA', 'Free Fix: Lesya', ?)", b, lesya);
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) VALUES (?, 'LF1', 'C1', 'ACCEPTED', ?, null, ?::jsonb)",
                b, Timestamp.from(Instant.now().minusSeconds(2 * 86400)), "[{\"teamMemberId\":\"TM-T\",\"durationMinutes\":90,\"serviceVariationId\":\"FIXLESYA\"}]");
        var reg = run();
        assertThat(reg.fixes()).isEmpty();
        assertThat(reg.redoNotes()).hasSize(1);
        assertThat(reg.redoNotes().get(0).originalMaster()).isEqualTo("Lesya Petrova");
        assertThat(reg.redoNotes().get(0).master()).isEqualTo("Tatiana Nazirova");
        assertThat(reg.redoNotes().get(0).note()).isEqualTo("90 min, estimate");
        assertThat(reg.redoNotes().get(0).recorded()).isFalse();
        var lesyaRow = reg.summary().stream().filter(r -> r.name().equals("Lesya Petrova")).findFirst().orElseThrow();
        assertThat(lesyaRow.redoCandidates()).isEqualTo(1);
        assertThat(lesyaRow.fixesOfOwnWork()).isZero();
    }

    @Test
    @DisplayName("exactly 60 minutes is still a fix; the same master redoing her own work needs no Redos entry")
    void sixtyIsAFixAndSameMasterIsRecorded() {
        jdbc.update("INSERT INTO fix_service_variation (business_id, square_variation_id, label, provider_id) VALUES (?, 'FIXLESYA', 'Free Fix: Lesya', ?)", b, lesya);
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) VALUES (?, 'S60', 'C1', 'ACCEPTED', ?, null, ?::jsonb)",
                b, Timestamp.from(Instant.now().minusSeconds(3 * 86400)), "[{\"teamMemberId\":\"TM-L\",\"durationMinutes\":60,\"serviceVariationId\":\"FIXLESYA\"}]");
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) VALUES (?, 'S120', 'C2', 'ACCEPTED', ?, null, ?::jsonb)",
                b, Timestamp.from(Instant.now().minusSeconds(86400)), "[{\"teamMemberId\":\"TM-L\",\"durationMinutes\":120,\"serviceVariationId\":\"FIXLESYA\"}]");
        var reg = run();
        assertThat(reg.fixes()).hasSize(1);
        assertThat(reg.fixes().get(0).bookingId()).isEqualTo("S60");
        assertThat(reg.redoNotes()).hasSize(1);
        assertThat(reg.redoNotes().get(0).recorded()).isTrue();
        var row = reg.summary().stream().filter(r -> r.name().equals("Lesya Petrova")).findFirst().orElseThrow();
        assertThat(row.redoCandidates()).isEqualTo(1); // the same-master redo is counted although no Redos entry exists
    }

    @Test
    @DisplayName("a master's month counts her own bookings, the fixes of her work and the redos, and lists them")
    void myMonth() {
        jdbc.update("INSERT INTO fix_service_variation (business_id, square_variation_id, label, provider_id) VALUES (?, 'FIXLESYA', 'Free Fix: Lesya', ?)", b, lesya);
        booking("MM1", 1, "C1", "TM-L", MAIN, "ACCEPTED", null);
        booking("MM2", 1, "C2", "TM-L", MAIN, "ACCEPTED", null);
        booking("MF1", 1, "C1", "TM-T", "FIXLESYA", "ACCEPTED", null);
        java.time.YearMonth ym = java.time.YearMonth.from(Instant.now().minusSeconds(86400 + 3600).atZone(ZoneId.of("America/Los_Angeles")));
        AtomicReference<QualityRegisterService.MyMonth> out = new AtomicReference<>();
        ctx.runAs(b, () -> out.set(service.myMonth(lesya, ym.getYear(), ym.getMonthValue())));
        assertThat(out.get().bookings()).isEqualTo(2);
        assertThat(out.get().fixes()).isEqualTo(1);
        assertThat(out.get().redos()).isZero();
        assertThat(out.get().fixesPer100()).isEqualTo(50.0);
        assertThat(out.get().items()).hasSize(1);
        assertThat(out.get().items().get(0).kind()).isEqualTo("FIX");
        assertThat(out.get().items().get(0).otherMaster()).isEqualTo("Tatiana Nazirova");
    }

    @Test
    @DisplayName("a redo by another master is queued for the Redos page only once her journal confirms more than an hour")
    void redoToRecordNeedsReportedTime() {
        jdbc.update("INSERT INTO fix_service_variation (business_id, square_variation_id, label, provider_id) VALUES (?, 'FIXLESYA', 'Free Fix: Lesya', ?)", b, lesya);
        Instant day = Instant.now().minusSeconds(2 * 86400);
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) VALUES (?, 'AR1', 'C1', 'ACCEPTED', ?, null, ?::jsonb)",
                b, Timestamp.from(day), "[{\"teamMemberId\":\"TM-T\",\"durationMinutes\":120,\"serviceVariationId\":\"FIXLESYA\"}]");
        assertThat(run().toRecord()).isEmpty(); // only an estimate so far
        String blocks = "{\"blocks\":[{\"key\":\"AR1\",\"start\":\"" + day + "\",\"end\":\"" + day.plusSeconds(100 * 60) + "\",\"kind\":\"APPT\"}],\"removed\":[]}";
        jdbc.update("INSERT INTO timecard_review (business_id, provider_id, work_date, mode, status, blocks_json) VALUES (?, ?, ?, 'DRAFT', 'WORKER_CONFIRMED', ?)",
                b, tatiana, LocalDate.now(ZoneId.of("America/Los_Angeles")).minusDays(2), blocks);
        var queued = run().toRecord();
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).originalId()).isEqualTo(lesya);
        assertThat(queued.get(0).redoId()).isEqualTo(tatiana);
        LocalDate d = day.atZone(ZoneId.of("America/Los_Angeles")).toLocalDate();
        jdbc.update("INSERT INTO redo (original_provider_id, redo_provider_id, original_date, redo_date, amount, created_by) VALUES (?, ?, ?, ?, 99, 'auto:AR1')", lesya, tatiana, d.minusDays(5), d);
        assertThat(run().toRecord()).isEmpty();
    }
}
