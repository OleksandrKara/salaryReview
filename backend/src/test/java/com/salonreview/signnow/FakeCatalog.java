package com.salonreview.signnow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.function.Consumer;

/**
 * The website's course list behind the catalog's transport. No network. The fixture
 * ({@code resources/academy/courses.json}) is the file the website's own build produced on
 * 2026-12-04, so its version hash also proves both sides compute it the same way.
 */
class FakeCatalog implements AgreementCourseCatalog.Transport {

    static final String URL = "https://site.test/academy/courses.json";
    static final String BROWS = "brows-permanent-makeup-basic";
    static final String BB_GLOW = "bb-glow";

    final ObjectMapper json = new ObjectMapper();
    final MovableClock clock;
    byte[] body = fixture();
    int status = 200;
    boolean down;
    int calls;

    FakeCatalog(Instant now) {
        clock = new MovableClock(now);
    }

    AgreementCourseCatalog catalog() {
        return new AgreementCourseCatalog(URL, this, clock);
    }

    static byte[] fixture() {
        try (InputStream in = FakeCatalog.class.getClassLoader().getResourceAsStream("academy/courses.json")) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Changes one course the way a website release would, with a new version hash. */
    void edit(String slug, Consumer<ObjectNode> change) {
        try {
            ObjectNode root = (ObjectNode) json.readTree(body);
            root.path("courses").forEach(course -> {
                if (course.path("slug").asText().equals(slug)) change.accept((ObjectNode) course);
            });
            root.put("version", AgreementCourseCatalog.sha256(AgreementCourseCatalog.canonical(root.path("courses"))));
            body = json.writeValueAsString(root).getBytes(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Lets the cached copy expire. */
    void expire() {
        clock.now = clock.now.plus(Duration.ofMinutes(11));
    }

    @Override
    public AgreementCourseCatalog.Response get(String url) throws Exception {
        calls++;
        if (down) throw new java.net.ConnectException("down");
        return new AgreementCourseCatalog.Response(status, body);
    }

    static final class MovableClock extends Clock {
        Instant now;

        MovableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
