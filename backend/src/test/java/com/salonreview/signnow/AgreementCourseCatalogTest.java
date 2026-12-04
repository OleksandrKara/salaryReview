package com.salonreview.signnow;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgreementCourseCatalogTest {

    private final FakeCatalog site = new FakeCatalog(Instant.parse("2026-12-01T20:00:00Z"));
    private final AgreementCourseCatalog catalog = site.catalog();

    private void failsWith(String part) {
        assertThatThrownBy(catalog::catalog).isInstanceOfSatisfying(AgreementException.class,
                e -> assertThat(e.code()).isEqualTo("CATALOG")).hasMessageContaining(part)
                .hasMessageContaining("No agreement was made");
    }

    @Test
    @DisplayName("the website's own file is accepted: its hash is computed the same way here")
    void websiteFile() {
        AgreementCourseCatalog.Catalog current = catalog.catalog();

        assertThat(current.courses()).hasSize(10);
        AgreementCourseCatalog.Course brows = current.bySlug(FakeCatalog.BROWS).orElseThrow();
        assertThat(brows.name()).isEqualTo("Brows Basic Course (Shading, Ombre)");
        assertThat(brows.price()).isEqualByComparingTo("2470");
        assertThat(brows.classHours()).isEqualTo(21);
        assertThat(brows.days()).extracting(AgreementCourseCatalog.Day::title).containsExactly("Day 1", "Day 2");
        assertThat(brows.program()).hasSize(6);
        assertThat(brows.sourceUrl()).isEqualTo("https://site.test/academy/courses/brows-permanent-makeup-basic/");
        assertThat(current.bySlug(FakeCatalog.BB_GLOW).orElseThrow().classHours()).isNull();
    }

    @Test
    @DisplayName("snapshot: course fields, source, time, catalog version; the course hash follows the course only")
    void snapshot() throws Exception {
        AgreementCourseCatalog.Snapshot first = catalog.snapshot(catalog.catalog(), FakeCatalog.BROWS);
        var stored = site.json.readTree(first.json());
        assertThat(stored.path("sourceUrl").asText()).endsWith("/academy/courses/brows-permanent-makeup-basic/");
        assertThat(stored.path("fetchedAt").asText()).isEqualTo("2026-12-01T20:00:00Z");
        assertThat(stored.path("version").asText()).isEqualTo(first.version()).hasSize(64);
        assertThat(stored.path("program")).hasSize(6);
        assertThat(first.sha256()).hasSize(64);

        site.edit(FakeCatalog.BB_GLOW, c -> c.put("priceUsd", 450));
        site.expire();
        AgreementCourseCatalog.Snapshot other = catalog.snapshot(catalog.catalog(), FakeCatalog.BROWS);
        assertThat(other.version()).isNotEqualTo(first.version());
        assertThat(other.sha256()).isEqualTo(first.sha256());

        site.edit(FakeCatalog.BROWS, c -> c.put("duration", "3 days"));
        site.expire();
        assertThat(catalog.snapshot(catalog.catalog(), FakeCatalog.BROWS).sha256()).isNotEqualTo(first.sha256());
        assertThatThrownBy(() -> catalog.snapshot(catalog.catalog(), "no-such-course"))
                .isInstanceOfSatisfying(AgreementException.class, e -> assertThat(e.code()).isEqualTo("COURSE"));
    }

    @Test
    @DisplayName("cached for ten minutes; an expired copy is never used when the website is unreadable")
    void cache() {
        catalog.catalog();
        site.down = true;
        site.clock.now = site.clock.now.plus(Duration.ofMinutes(9));
        assertThat(catalog.catalog().courses()).hasSize(10);
        assertThat(site.calls).isEqualTo(1);

        site.clock.now = site.clock.now.plus(Duration.ofMinutes(1));
        failsWith("ConnectException");
        failsWith("ConnectException");
        site.down = false;
        assertThat(catalog.catalog().courses()).hasSize(10);
    }

    @Test
    @DisplayName("a wrong status, a page instead of JSON, a wrong hash or a broken course stops everything")
    void badAnswers() {
        site.status = 404;
        failsWith("HTTP 404");
        site.status = 200;
        site.body = "<html>".getBytes(StandardCharsets.UTF_8);
        failsWith("not JSON");
        site.body = new String(FakeCatalog.fixture(), StandardCharsets.UTF_8).replace("2470", "2471")
                .getBytes(StandardCharsets.UTF_8);
        failsWith("version hash");
        site.body = FakeCatalog.fixture();
        site.edit(FakeCatalog.BROWS, c -> c.remove("duration"));
        failsWith("duration");
    }

    @Test
    @DisplayName("a course without a list price is offered with none")
    void noPrice() {
        site.edit(FakeCatalog.BB_GLOW, c -> c.putNull("priceUsd"));
        assertThat(catalog.catalog().bySlug(FakeCatalog.BB_GLOW).orElseThrow().price()).isNull();
    }
}
