package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest
@Transactional
class PayTermsServiceTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PayTermsService service;

    private long business() {
        return businesses.saveAndFlush(Business.builder().name("PT").shortCode("pt-" + UUID.randomUUID())
                .timezone("America/Los_Angeles").active(true).build()).getId();
    }

    private long provider(long b, String type) {
        return jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) VALUES ('P', 'P One', ?, ?) RETURNING id",
                Long.class, b, type);
    }

    @Test
    @DisplayName("the minimum wage follows the date: $17.75 in 2026, $18.35 from 2027")
    void minimumWageByDate() {
        assertThat(service.minimumWageCents(LocalDate.of(2026, 12, 31))).isEqualTo(1775);
        assertThat(service.minimumWageCents(LocalDate.of(2027, 1, 1))).isEqualTo(1835);
        assertThat(service.minimumWageCents(LocalDate.of(2027, 6, 1))).isEqualTo(1835);
    }

    @Test
    @DisplayName("new terms close the open ones the day before and are read back by date")
    void termsByDate() {
        long b = business();
        long p = provider(b, "W2_COMMISSION");
        service.start(b, p, new BigDecimal("0.42"), 1850, 30, 1000, null, "GROSS", LocalDate.of(2027, 1, 16));
        service.start(b, p, new BigDecimal("0.43"), 1850, 30, 1000, new BigDecimal("0.45"), "GROSS", LocalDate.of(2027, 3, 1));

        assertThat(service.on(b, p, LocalDate.of(2027, 1, 15))).isEmpty();
        var jan = service.on(b, p, LocalDate.of(2027, 1, 20)).orElseThrow();
        assertThat(jan.terms().percent()).isEqualByComparingTo("0.42");
        assertThat(jan.terms().guaranteePercent()).isNull();
        assertThat(jan.terms().minimumWageCents()).isEqualTo(1835);
        assertThat(jan.effectiveTo()).isEqualTo(LocalDate.of(2027, 2, 28));
        var march = service.on(b, p, LocalDate.of(2027, 3, 1)).orElseThrow();
        assertThat(march.terms().percent()).isEqualByComparingTo("0.43");
        assertThat(march.terms().guaranteePercent()).isEqualByComparingTo("0.45");
        assertThat(march.effectiveTo()).isNull();
    }

    @Test
    @DisplayName("terms are only for W2 employees paid a percentage, and must be sensible")
    void validation() {
        long b = business();
        long hourly = provider(b, "W2");
        long pct = provider(b, "W2_COMMISSION");
        LocalDate d = LocalDate.of(2027, 1, 16);
        assertThatThrownBy(() -> service.start(b, hourly, new BigDecimal("0.42"), 1850, 30, 1000, null, "GROSS", d))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.start(b, pct, new BigDecimal("1.20"), 1850, 30, 1000, null, "GROSS", d))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.start(b, pct, new BigDecimal("0.42"), 0, 30, 1000, null, "GROSS", d))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.start(b, pct, new BigDecimal("0.42"), 1850, 30, 1000, null, "GROSS_AND_NET", d))
                .isInstanceOf(ResponseStatusException.class);
    }
}
