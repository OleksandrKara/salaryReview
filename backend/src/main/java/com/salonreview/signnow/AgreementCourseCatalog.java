package com.salonreview.signnow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The Academy courses as the website publishes them ({@code /academy/courses.json}, built from
 * {@code lib/academy.ts} in pmu-annakara-home). It is the only source of course names, default
 * prices and the text of Schedule A. A copy older than ten minutes is never used: when the website
 * cannot be read, no agreement is made.
 */
@Service
public class AgreementCourseCatalog {

    private static final Logger log = LoggerFactory.getLogger(AgreementCourseCatalog.class);
    static final Duration TTL = Duration.ofMinutes(10);
    private static final int MAX_BYTES = 1_000_000;
    private static final Pattern SLUG = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Pattern WORKLOAD = Pattern.compile("PT(\\d{1,4})H");

    /** One HTTP GET; replaceable in tests. */
    interface Transport {
        Response get(String url) throws Exception;
    }

    record Response(int status, byte[] body) {
    }

    public record Day(String title, List<String> points) {
    }

    /** {@code price} is the website's list price, or {@code null} when it lists none. */
    public record Course(String slug, String name, String mode, String duration, Integer classHours,
                         BigDecimal price, String level, String category, List<String> program, List<Day> days,
                         List<String> kit, String sourceUrl) {
    }

    /** {@code json} holds the selected fields of each course, in the order of {@code courses}. */
    public record Catalog(String version, String generatedAt, Instant fetchedAt, List<Course> courses,
                          List<ObjectNode> json) {

        public Optional<Course> bySlug(String slug) {
            return courses.stream().filter(c -> c.slug().equals(slug)).findFirst();
        }
    }

    /** One course as it stood at {@code fetchedAt}: what is stored with an agreement.
     * {@code json} is the stored document, {@code sha256} the hash of the course fields alone. */
    public record Snapshot(Course course, String json, String sha256, String version, Instant fetchedAt) {
    }

    private static final String[] FIELDS = {"slug", "name", "mode", "duration", "workload", "priceUsd", "level",
            "category", "program", "days", "kit"};

    private final String url;
    private final Transport transport;
    private final Clock clock;
    private final ObjectMapper mapper = new ObjectMapper();
    private Catalog cached;

    @Autowired
    public AgreementCourseCatalog(
            @Value("${app.academy.courses-url:https://pmu-annakara.com/academy/courses.json}") String url) {
        this(url, httpTransport(), Clock.systemUTC());
    }

    AgreementCourseCatalog(String url, Transport transport, Clock clock) {
        this.url = url;
        this.transport = transport;
        this.clock = clock;
    }

    private static Transport httpTransport() {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        return url -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/json").header("User-Agent", "salonreview-agreements/1.0")
                    .GET().build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return new Response(response.statusCode(), response.body());
        };
    }

    /** The current catalog, at most ten minutes old. */
    public synchronized Catalog catalog() {
        Instant now = clock.instant();
        if (cached != null && now.isBefore(cached.fetchedAt().plus(TTL))) return cached;
        cached = null;
        try {
            Response response = transport.get(url);
            if (response.status() != 200) throw new IllegalStateException("HTTP " + response.status());
            cached = parse(response.body(), now);
            return cached;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("the request was interrupted");
        } catch (IllegalStateException e) {
            throw unavailable(e.getMessage());
        } catch (Exception e) {
            throw unavailable(e.getClass().getSimpleName());
        }
    }

    public Snapshot snapshot(Catalog catalog, String slug) {
        int index = -1;
        for (int i = 0; i < catalog.courses().size(); i++) {
            if (catalog.courses().get(i).slug().equals(slug)) index = i;
        }
        if (index < 0) throw new AgreementException(HttpStatus.BAD_REQUEST, "COURSE", "Choose a course");
        Course course = catalog.courses().get(index);
        ObjectNode fields = catalog.json().get(index);
        ObjectNode stored = fields.deepCopy();
        stored.put("sourceUrl", course.sourceUrl());
        stored.put("fetchedAt", catalog.fetchedAt().toString());
        stored.put("version", catalog.version());
        return new Snapshot(course, stored.toString(), sha256(canonical(fields)), catalog.version(),
                catalog.fetchedAt());
    }

    private Catalog parse(byte[] body, Instant now) {
        if (body == null || body.length == 0 || body.length > MAX_BYTES) throw bad("unexpected size");
        JsonNode root;
        try {
            root = mapper.readTree(body);
        } catch (java.io.IOException e) {
            throw bad("not JSON");
        }
        String version = text(root, "version");
        String generatedAt = text(root, "generatedAt");
        JsonNode list = root.path("courses");
        if (!list.isArray() || list.isEmpty() || list.size() > 100) throw bad("no course list");
        if (!sha256(canonical(list)).equals(version)) throw bad("the version hash does not match the courses");
        List<Course> courses = new ArrayList<>();
        List<ObjectNode> selected = new ArrayList<>();
        Set<String> slugs = new HashSet<>();
        for (JsonNode node : list) {
            Course course = course(node);
            if (!slugs.add(course.slug())) throw bad("duplicate course " + course.slug());
            courses.add(course);
            ObjectNode fields = mapper.createObjectNode();
            for (String field : FIELDS) {
                if (node.has(field)) fields.set(field, node.get(field));
            }
            selected.add(fields);
        }
        return new Catalog(version, generatedAt, now, List.copyOf(courses), List.copyOf(selected));
    }

    private Course course(JsonNode node) {
        String slug = text(node, "slug");
        if (!SLUG.matcher(slug).matches() || slug.length() > 100) throw bad("bad slug");
        String name = text(node, "name");
        if (name.length() > 80) throw bad("the name of " + slug + " is too long");
        Integer hours = null;
        if (node.hasNonNull("workload")) {
            var m = WORKLOAD.matcher(node.get("workload").asText());
            if (!m.matches()) throw bad("bad workload of " + slug);
            hours = Integer.valueOf(m.group(1));
        }
        if (!node.has("priceUsd")) throw bad("no priceUsd for " + slug);
        BigDecimal price = null;
        JsonNode amount = node.get("priceUsd");
        if (!amount.isNull()) {
            if (!amount.isNumber() || amount.decimalValue().signum() <= 0
                    || amount.decimalValue().compareTo(BigDecimal.valueOf(100_000)) > 0) {
                throw bad("bad price of " + slug);
            }
            price = amount.decimalValue();
        }
        List<Day> days = new ArrayList<>();
        if (node.has("days")) {
            if (!node.get("days").isArray()) throw bad("bad days of " + slug);
            for (JsonNode day : node.get("days")) days.add(new Day(text(day, "title"), strings(day, "points", slug)));
        }
        String base = url.replaceFirst("courses\\.json(\\?.*)?$", "courses/");
        return new Course(slug, name, text(node, "mode"), text(node, "duration"), hours, price, text(node, "level"),
                text(node, "category"), node.has("program") ? strings(node, "program", slug) : List.of(),
                List.copyOf(days), node.has("kit") ? strings(node, "kit", slug) : List.of(), base + slug + "/");
    }

    private static List<String> strings(JsonNode node, String field, String slug) {
        JsonNode list = node.path(field);
        if (!list.isArray()) throw bad("bad " + field + " of " + slug);
        List<String> out = new ArrayList<>();
        for (JsonNode item : list) {
            if (!item.isTextual() || item.asText().isBlank()) throw bad("bad " + field + " of " + slug);
            out.add(item.asText());
        }
        return List.copyOf(out);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) throw bad("missing " + field);
        return value.asText();
    }

    /** JSON with object keys sorted at every level and no spaces, as the website computes it. */
    static String canonical(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            for (Iterator<String> names = node.fieldNames(); names.hasNext(); ) {
                String name = names.next();
                sorted.put(name, node.get(name));
            }
            StringBuilder out = new StringBuilder("{");
            sorted.forEach((name, value) -> out.append(out.length() > 1 ? "," : "")
                    .append(com.fasterxml.jackson.databind.node.TextNode.valueOf(name)).append(':')
                    .append(canonical(value)));
            return out.append('}').toString();
        }
        if (node.isArray()) {
            StringBuilder out = new StringBuilder("[");
            for (JsonNode item : node) out.append(out.length() > 1 ? "," : "").append(canonical(item));
            return out.append(']').toString();
        }
        return node.toString();
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static IllegalStateException bad(String what) {
        return new IllegalStateException("unexpected format: " + what);
    }

    private AgreementException unavailable(String reason) {
        log.warn("Academy course list not read from {}: {}", url, reason);
        return new AgreementException(HttpStatus.BAD_GATEWAY, "CATALOG",
                "The course list on the website could not be read (" + reason
                        + "). No agreement was made. Try again in a few minutes.");
    }
}
