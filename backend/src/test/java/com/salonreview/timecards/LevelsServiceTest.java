package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import java.util.ArrayList;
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
class LevelsServiceTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LevelsService service;
    @Autowired private CurrentBusinessContext ctx;

    private static LevelsService.Metrics metrics(Double pace, int paceN, Double prep, Double cleanup, int days, Double fixes, int redos, int bookings) {
        return new LevelsService.Metrics(pace, paceN, prep, cleanup, days, fixes, redos, bookings, 120.0, 90);
    }

    private static List<LevelsService.LevelView> views(LevelsService.Metrics m) {
        List<LevelsService.LevelView> out = new ArrayList<>();
        for (LevelsService.Level l : LevelsService.LADDER) out.add(LevelsService.view(l, m));
        return out;
    }

    @Test
    @DisplayName("a master who meets level 4 and is set at level 3 is shown as qualifying for 4")
    void qualifiesUp() {
        var m = metrics(85.0, 30, 8.0, 9.0, 40, 2.0, 0, 120);
        var g = LevelsService.decide(1L, "A", 3, m, views(m));
        assertThat(g.status()).isEqualTo("UP");
        assertThat(g.qualifiesFor()).isEqualTo(4);
    }

    @Test
    @DisplayName("a master below her own level's pace is shown as DOWN with the failing requirement")
    void fallsDown() {
        var m = metrics(150.0, 30, 8.0, 9.0, 40, 2.0, 0, 120);
        var g = LevelsService.decide(1L, "A", 3, m, views(m));
        assertThat(g.status()).isEqualTo("DOWN");
        assertThat(g.failing()).containsExactly("PACE");
    }

    @Test
    @DisplayName("too little data is not a failure")
    void noDataIsNotDown() {
        var m = metrics(150.0, 3, 20.0, 20.0, 2, null, 0, 5);
        var g = LevelsService.decide(1L, "A", 3, m, views(m));
        assertThat(g.status()).isEqualTo("NO_DATA");
        assertThat(g.failing()).isEmpty();
    }

    @Test
    @DisplayName("more than 2 redos in 90 days fails every level that has a redo limit; no level set gives NO_LEVEL")
    void redosAndNoLevel() {
        var m = metrics(100.0, 30, 8.0, 9.0, 40, 1.0, 3, 120);
        assertThat(LevelsService.decide(1L, "A", 3, m, views(m)).failing()).contains("REDOS");
        assertThat(LevelsService.decide(1L, "A", null, m, views(m)).status()).isEqualTo("NO_LEVEL");
    }

    @Test
    @DisplayName("earnings estimate: hours times rate plus the bonus over the half-month threshold")
    void estimate() {
        var m = metrics(100.0, 30, 8.0, 9.0, 40, 1.0, 0, 240); // 40 per half month
        var l3 = LevelsService.view(LevelsService.LADDER.get(2), m);
        assertThat(l3.monthlyEstimate()).isEqualTo((int) Math.round(120 * 21.00 + 2 * (40 - 30) * 10));
    }

    @Test
    @DisplayName("the owner sets and clears a level, only for W2 masters")
    void setsLevel() {
        long b = businesses.saveAndFlush(Business.builder().name("LV").shortCode("lv-" + UUID.randomUUID()).timezone("America/Los_Angeles").active(true).build()).getId();
        long w2 = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('W', 'W Two', ?, 'W2') RETURNING id", Long.class, b);
        long p1099 = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('P', 'P Ten', ?, '1099') RETURNING id", Long.class, b);
        ctx.runAs(b, () -> {
            service.setLevel(w2, 3, "owner");
            assertThat(service.growth(w2).level()).isEqualTo(3);
            service.setLevel(w2, 4, "owner");
            assertThat(service.growth(w2).level()).isEqualTo(4);
            assertThat(service.overview()).hasSize(1);
            service.setLevel(w2, null, "owner");
            assertThat(service.growth(w2).level()).isNull();
        });
        AtomicReference<Boolean> rejected = new AtomicReference<>(false);
        ctx.runAs(b, () -> {
            try { service.setLevel(p1099, 2, "owner"); } catch (org.springframework.web.server.ResponseStatusException e) { rejected.set(true); }
        });
        assertThat(rejected.get()).isTrue();
    }

    @Test
    @DisplayName("a W2 master paid a percentage is leveled like an hourly one, and the database knows the type")
    void percentageMasterHasALevelToo() {
        long b = businesses.saveAndFlush(Business.builder().name("LC").shortCode("lc-" + UUID.randomUUID()).timezone("America/Los_Angeles").active(true).build()).getId();
        long hourly = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('H', 'H Hourly', ?, 'W2') RETURNING id", Long.class, b);
        long piece = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('C', 'C Percent', ?, 'W2_COMMISSION') RETURNING id", Long.class, b);
        jdbc.update("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('X', 'X Contractor', ?, '1099')", b);
        ctx.runAs(b, () -> {
            service.setLevel(piece, 3, "owner");
            assertThat(service.growth(piece).level()).isEqualTo(3);
            assertThat(service.overview()).hasSize(2);
            assertThat(service.overview()).extracting(LevelsService.Growth::providerId).containsExactlyInAnyOrder(hourly, piece);
        });
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> jdbc.update("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('Z', 'Z Bad', ?, 'W3')", b));
    }
}
