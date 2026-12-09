package com.salonreview.landing;

import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** A site consultation counts for its landing page even when the Square booking made the contact first; real Postgres, rolled back. */
@SpringBootTest
@Transactional
class ContactLandingSlugTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LandingWriteRepository repository;

    private static final LandingUserAgents.Context CTX = new LandingUserAgents.Context("UA", "mobile", "iOS", "17", "Safari", "17", "203.0.113.5");

    private String slugOf(long b, String phone) {
        return jdbc.queryForObject("SELECT COALESCE(landing_page_slug, '') FROM marketing.contacts WHERE business_id = ? AND phone_number = ?", String.class, b, phone);
    }

    private void booked(long b, String phone, String slug) {
        repository.updateContactAfterBooking(b, phone, "Jane", "jane@example.com", "Google Ads", "google", "cpc", "Inweb_PMax", null,
                slug, "Default", CTX, true, true, "CUST1", "BK1", "ACCEPTED", Instant.parse("2027-01-10T18:00:00Z"),
                "Online Consultation", BigDecimal.ZERO, "Anna");
    }

    @Test
    @DisplayName("the contact made first by the Square booking gets the landing page when the site's call arrives; a set page is kept")
    void slugFilledWhenEmptyAndKeptWhenSet() {
        long b = businesses.save(Business.builder().name("Slug").shortCode("sl-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
        jdbc.update("INSERT INTO marketing.contacts (business_id, phone_number, given_name, original_traffic_source, marketing_traffic_source) VALUES (?, '+16195550101', 'Jane', 'Google Ads', 'Google Ads')", b);

        booked(b, "+16195550101", "pmu-book");
        assertThat(slugOf(b, "+16195550101")).isEqualTo("pmu-book");

        booked(b, "+16195550101", "pmu-website"); // a later booking from another page does not rewrite the first page
        assertThat(slugOf(b, "+16195550101")).isEqualTo("pmu-book");

        booked(b, "+16195550102", "pmu-website"); // a new contact gets it as before
        assertThat(slugOf(b, "+16195550102")).isEqualTo("pmu-website");
    }

    @Test
    @DisplayName("V253 copies the landing page of the booking's submission onto contacts that lack it")
    void backfill() throws Exception {
        long b = businesses.save(Business.builder().name("Back").shortCode("bf-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
        jdbc.update("INSERT INTO marketing.contacts (business_id, phone_number, given_name, square_booking_id) VALUES (?, '+16195550103', 'A', 'BKA')", b);
        jdbc.update("INSERT INTO marketing.contacts (business_id, phone_number, given_name, square_booking_id, landing_page_slug) VALUES (?, '+16195550104', 'B', 'BKB', 'academy')", b);
        jdbc.update("INSERT INTO marketing.submissions (business_id, submission_type, square_booking_id, landing_page_slug, variant_name, occurred_at) VALUES (?, 'booking', 'BKA', 'pmu-book', 'Default', now())", b);
        jdbc.update("INSERT INTO marketing.submissions (business_id, submission_type, square_booking_id, landing_page_slug, variant_name, occurred_at) VALUES (?, 'booking', 'BKB', 'pmu-website', 'Default', now())", b);

        String sql = new String(new ClassPathResource("db/migration/V253__contact_landing_slug_backfill.sql").getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        jdbc.execute(sql);
        jdbc.execute(sql);

        assertThat(slugOf(b, "+16195550103")).isEqualTo("pmu-book");
        assertThat(slugOf(b, "+16195550104")).isEqualTo("academy");
    }
}
