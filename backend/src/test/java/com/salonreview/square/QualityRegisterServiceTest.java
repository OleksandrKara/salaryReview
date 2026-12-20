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
    @DisplayName("a fix is the client's own master's work by default, the note wins, and an unknown one needs attention")
    void fixesAreAttributed() {
        booking("M1", 10, "C1", "TM-L", MAIN, "ACCEPTED", null);       // Lesya's visit
        booking("F1", 3, "C1", "TM-L", FIX, "ACCEPTED", null);          // her own fix
        booking("F2", 5, "C2", "TM-L", FIX, "ACCEPTED", "фикс после Байан. Салон оплатит"); // Lesya fixes Bayan's work
        booking("F3", 4, "C3", "TM-B", FIX, "ACCEPTED", null);          // nothing to tie it to
        var reg = run();
        assertThat(reg.fixes()).hasSize(3);
        var f1 = reg.fixes().stream().filter(f -> f.bookingId().equals("F1")).findFirst().orElseThrow();
        assertThat(f1.fixer()).isEqualTo("Lesya Petrova");
        assertThat(f1.originalMaster()).isEqualTo("Lesya Petrova");
        assertThat(f1.how()).isEqualTo("client's previous visit");
        var f2 = reg.fixes().stream().filter(f -> f.bookingId().equals("F2")).findFirst().orElseThrow();
        assertThat(f2.fixer()).isEqualTo("Lesya Petrova");
        assertThat(f2.originalMaster()).isEqualTo("Bayan Dandiyeva");
        assertThat(f2.how()).isEqualTo("from the note");
        assertThat(reg.fixes().stream().filter(f -> f.bookingId().equals("F3")).findFirst().orElseThrow().needsAttention()).isTrue();
        var lesyaRow = reg.summary().stream().filter(r -> r.name().equals("Lesya Petrova")).findFirst().orElseThrow();
        assertThat(lesyaRow.fixesOfOwnWork()).isEqualTo(1);
        assertThat(lesyaRow.bookings()).isEqualTo(1);
        assertThat(lesyaRow.fixesPer100()).isEqualTo(100.0);
        var bayanRow = reg.summary().stream().filter(r -> r.name().equals("Bayan Dandiyeva")).findFirst().orElseThrow();
        assertThat(bayanRow.fixesOfOwnWork()).isEqualTo(1); // Lesya's fix of Bayan's work counts against Bayan
    }

    @Test
    @DisplayName("a booking note that says redo is a candidate until a matching Redos entry exists")
    void redoNotesAreCandidates() {
        booking("R1", 6, "C4", "TM-T", MAIN, "ACCEPTED", "Redo after Olesya Russian gel overlay manicure");
        var reg = run();
        assertThat(reg.redoNotes()).hasSize(1);
        assertThat(reg.redoNotes().get(0).originalMaster()).isEqualTo("Lesya Petrova");
        assertThat(reg.redoNotes().get(0).recorded()).isFalse();
        var lesyaRow = reg.summary().stream().filter(r -> r.name().equals("Lesya Petrova")).findFirst().orElseThrow();
        assertThat(lesyaRow.redoCandidates()).isEqualTo(1);
        LocalDate day = Instant.now().minusSeconds(6 * 86400 + 3600).atZone(ZoneId.of("America/Los_Angeles")).toLocalDate();
        jdbc.update("INSERT INTO redo (original_provider_id, redo_provider_id, original_date, redo_date, amount, created_by) VALUES (?, ?, ?, ?, 99, 'test')", lesya, tatiana, day.minusDays(5), day);
        var after = run();
        assertThat(after.redoNotes().get(0).recorded()).isTrue();
        var row = after.summary().stream().filter(r -> r.name().equals("Lesya Petrova")).findFirst().orElseThrow();
        assertThat(row.redos()).isEqualTo(1);
        assertThat(row.redoCandidates()).isZero();
    }

    @Test
    @DisplayName("an author service names whose work it is; a mismatch with the client's last visit is flagged, the note still settles it")
    void authorServiceWins() {
        jdbc.update("INSERT INTO fix_service_variation (business_id, square_variation_id, label, provider_id) VALUES (?, 'FIXBAYAN', 'Free Fix: Bayan', ?)", b, bayan);
        booking("M5", 8, "C1", "TM-L", MAIN, "ACCEPTED", null);         // the client was with Lesya
        booking("A1", 3, "C1", "TM-T", "FIXBAYAN", "ACCEPTED", null);   // but the fix service says Bayan
        booking("A2", 2, "C2", "TM-T", "FIXBAYAN", "ACCEPTED", null);   // no earlier visit: the service alone decides
        booking("A3", 1, "C1", "TM-T", "FIXBAYAN", "ACCEPTED", "fix after Bayan, mistake in the service"); // a note agrees with the service
        var reg = run();
        var a1 = reg.fixes().stream().filter(f -> f.bookingId().equals("A1")).findFirst().orElseThrow();
        assertThat(a1.originalMaster()).isEqualTo("Bayan Dandiyeva");
        assertThat(a1.needsAttention()).isTrue();
        assertThat(a1.how()).contains("previous visit was with Lesya Petrova");
        var a2 = reg.fixes().stream().filter(f -> f.bookingId().equals("A2")).findFirst().orElseThrow();
        assertThat(a2.originalMaster()).isEqualTo("Bayan Dandiyeva");
        assertThat(a2.needsAttention()).isFalse();
        assertThat(a2.how()).isEqualTo("service chosen");
        assertThat(reg.fixes().stream().filter(f -> f.bookingId().equals("A3")).findFirst().orElseThrow().needsAttention()).isFalse();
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
        assertThat(reg.redoNotes().get(0).note()).contains("over 60 minutes (90 min, estimate)");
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
    }

    @Test
    @DisplayName("a fix whose note says redo is flagged for a decision")
    void redoNoteOnAFixIsFlagged() {
        booking("LF2", 1, "C1", "TM-L", FIX, "ACCEPTED", "Redo (same master)");
        var reg = run();
        assertThat(reg.fixes().stream().filter(f -> f.bookingId().equals("LF2")).findFirst().orElseThrow().how()).contains("is it a redo?");
    }

    @Test
    @DisplayName("an estimate of 2 hours becomes a fix when the master reports 55 minutes, and stays a redo when she reports 100")
    void reportedTimeDecides() {
        jdbc.update("INSERT INTO fix_service_variation (business_id, square_variation_id, label, provider_id) VALUES (?, 'FIXLESYA', 'Free Fix: Lesya', ?)", b, lesya);
        Instant day = Instant.now().minusSeconds(2 * 86400);
        for (String id : new String[]{"E1", "E2"}) {
            jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, appointment_segments_json) VALUES (?, ?, 'C1', 'ACCEPTED', ?, null, ?::jsonb)",
                    b, id, Timestamp.from(day), "[{\"teamMemberId\":\"TM-T\",\"durationMinutes\":120,\"serviceVariationId\":\"FIXLESYA\"}]");
        }
        // Before anything is reported both are 2-hour estimates, so both are redos.
        assertThat(run().redoNotes()).hasSize(2);
        String s1 = day.toString(), e1 = day.plusSeconds(55 * 60).toString(), e2 = day.plusSeconds(100 * 60).toString();
        String blocks = "{\"blocks\":[{\"key\":\"E1\",\"start\":\"" + s1 + "\",\"end\":\"" + e1 + "\",\"kind\":\"APPT\"},{\"key\":\"E2\",\"start\":\"" + s1 + "\",\"end\":\"" + e2 + "\",\"kind\":\"APPT\"}],\"removed\":[]}";
        jdbc.update("INSERT INTO timecard_review (business_id, provider_id, work_date, mode, status, blocks_json) VALUES (?, ?, ?, 'DRAFT', 'WORKER_CONFIRMED', ?)",
                b, tatiana, LocalDate.now(ZoneId.of("America/Los_Angeles")).minusDays(2), blocks);
        var reg = run();
        assertThat(reg.fixes()).hasSize(1);
        assertThat(reg.fixes().get(0).bookingId()).isEqualTo("E1");
        assertThat(reg.fixes().get(0).minutes()).isEqualTo(55);
        assertThat(reg.fixes().get(0).timeSource()).isEqualTo("reported");
        assertThat(reg.redoNotes()).hasSize(1);
        assertThat(reg.redoNotes().get(0).note()).contains("100 min, reported");
    }
}
