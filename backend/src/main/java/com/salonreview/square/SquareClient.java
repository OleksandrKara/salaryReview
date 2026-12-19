package com.salonreview.square;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.salonreview.config.SquareProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thin read-only client over the Square Connect v2 REST API, authenticated with the salon's access
 * token. Only the fields the salary calculation needs are mapped; unknown JSON is ignored so Square
 * API version drift doesn't break deserialization.
 *
 * <p>Money in Square is integer minor units (cents); {@link #toDollars(Money)} converts to the
 * {@link BigDecimal} dollars the rest of the app works in.
 */
@Component
public class SquareClient {

    private static final Logger log = LoggerFactory.getLogger(SquareClient.class);

    private static final int PAGE_LIMIT = 100;

    private final RestClient http;
    private final String locationId;

    @Autowired
    public SquareClient(SquareProperties props) {
        this(props, new java.util.concurrent.ConcurrentHashMap<>());
    }

    /** Real constructor — {@link SquareClientProvider} calls this one directly, passing a
     * customer-resolution cache that outlives this instance (see {@code customerCache}'s own doc:
     * names/ids never change, so there's no correctness reason to lose it every time the provider
     * rebuilds a client for a credential rotation — see {@link SquareClientProvider#CLIENT_TTL}).
     * The single-arg constructor above exists only for callers (tests, and Spring's own
     * {@code @Autowired} bean wiring, unused in practice — every real caller goes through {@link
     * SquareClientProvider}) that don't have a shared cache to hand it; each such caller simply
     * gets a private one, same as before this cache was extracted out of the field initializer. */
    public SquareClient(SquareProperties props, Map<String, Customer> customerCache) {
        this.customerCache = customerCache;
        // Square's JSON is snake_case. Use a mapper dedicated to this client so we don't change the
        // app's own camelCase REST contract (the frontend depends on it).
        ObjectMapper squareMapper = JsonMapper.builder()
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .build();

        RestClient.Builder builder = RestClient.builder()
                .baseUrl(props.apiBaseUrl())
                .defaultHeader("Authorization", "Bearer " + props.getAccessToken())
                .defaultHeader("Content-Type", "application/json")
                .messageConverters(converters -> {
                    converters.clear();
                    converters.add(new MappingJackson2HttpMessageConverter(squareMapper));
                    converters.add(new StringHttpMessageConverter());
                });
        if (props.getApiVersion() != null && !props.getApiVersion().isBlank()) {
            builder.defaultHeader("Square-Version", props.getApiVersion());
        }
        this.http = builder.build();
        this.locationId = props.getLocationId();
    }

    /** Test-only constructor — points this client at an arbitrary {@link RestClient} (e.g. a local
     * fake server) instead of building one from real {@link SquareProperties}/credentials. */
    SquareClient(RestClient http, String locationId) {
        this.http = http;
        this.locationId = locationId;
        this.customerCache = new java.util.concurrent.ConcurrentHashMap<>();
    }

    // Bounded concurrency for outbound Square calls — see docs/CACHING.md. bookingsForCustomer's
    // per-window virtual-thread fan-out, and parallelStream() over contacts/customers in
    // MarketingAnalyticsService/MarketingContactsService, deliberately issue many Square calls at
    // once to keep page loads fast — but with no cap that fan-out can burst past 100 simultaneous
    // requests for a single page load (N customers x ~20 booking-history windows each) and trip
    // Square's real per-merchant RATE_LIMIT_ERROR. Every raw HTTP call in this client passes
    // through this single gate, so every caller is protected uniformly without needing to
    // coordinate limits themselves.
    static final int MAX_CONCURRENT_SQUARE_CALLS = 6; // package-private: used by SquareClientConcurrencyTest
    private final java.util.concurrent.Semaphore squareCallPermits =
            new java.util.concurrent.Semaphore(MAX_CONCURRENT_SQUARE_CALLS, /* fair */ true);

    private <T> T throttled(java.util.function.Supplier<T> call) {
        boolean acquired = false;
        try {
            squareCallPermits.acquire();
            acquired = true;
            return call.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for a Square call permit", e);
        } finally {
            if (acquired) squareCallPermits.release();
        }
    }

    // Short-TTL cache of read-only Square data. A single settlement render pulls the same windows several
    // times over (the month aggregator, the no-show detection, and the no-show panel all hit overlapping
    // bookings/orders/team-members), and switching months re-pulls everything; without this each is a
    // fresh round of paginated HTTP. Brief staleness is fine — the UI shows a "synced" timestamp and a
    // Sync button. TTLs, the sync endpoint, the freshness model, and the outbound concurrency limit
    // (below) are documented in docs/CACHING.md.
    private record Cached<T>(T value, long expiresAtNanos) {}
    private final Map<String, Cached<?>> cache = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Instant lastFetchAt = Instant.now();

    @SuppressWarnings("unchecked")
    private <T> T cached(String key, Duration ttl, java.util.function.Supplier<T> loader) {
        Cached<?> c = cache.get(key);
        long now = System.nanoTime();
        if (c != null && c.expiresAtNanos() > now) return (T) c.value();
        T value = loader.get();
        cache.put(key, new Cached<>(value, now + ttl.toNanos()));
        lastFetchAt = Instant.now();
        return value;
    }

    /** When the most recent live Square pull happened (cache miss) — for an honest "synced N ago" badge. */
    public Instant lastFetchAt() { return lastFetchAt; }

    /** Drop all cached Square reads so the next call pulls fresh — backs the on-demand "Sync now" action. */
    public void invalidate() { cache.clear(); }

    /** Active team members (the providers, as Square knows them). */
    public List<TeamMember> activeTeamMembers() {
        return cached("teamMembers:active", Duration.ofMinutes(5),
                () -> searchTeamMembers(Map.of("query", Map.of("filter", Map.of("status", "ACTIVE")))));
    }

    /** All team members, including deactivated ones (so historical bookings still resolve a name). */
    public List<TeamMember> allTeamMembers() {
        return cached("teamMembers:all", Duration.ofMinutes(5), () -> searchTeamMembers(Map.of()));
    }

    /** Raw catalog objects of one type (ITEM or CATEGORY), cached briefly; backs the public
     * landing-page read endpoints, which need fields the typed catalog records do not carry. */
    public List<com.fasterxml.jackson.databind.JsonNode> landingCatalogObjects(String type) {
        return cached("landing:catalog:" + type, Duration.ofMinutes(5), () -> {
            List<com.fasterxml.jackson.databind.JsonNode> all = new ArrayList<>();
            String cursor = null;
            do {
                final String c = cursor;
                com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.get()
                        .uri(b -> {
                            b.path("/v2/catalog/list").queryParam("types", type);
                            if (c != null) b.queryParam("cursor", c);
                            return b.build();
                        })
                        .retrieve()
                        .body(com.fasterxml.jackson.databind.JsonNode.class));
                if (resp != null && resp.path("objects").isArray()) resp.path("objects").forEach(all::add);
                cursor = resp == null ? null : resp.path("cursor").asText(null);
            } while (cursor != null && !cursor.isBlank());
            return all;
        });
    }

    /** Active team members at the configured location, raw; cached briefly. */
    public List<com.fasterxml.jackson.databind.JsonNode> landingTeamMembers() {
        return cached("landing:team", Duration.ofMinutes(5), () -> {
            Map<String, Object> body = Map.of("query", Map.of("filter",
                    Map.of("location_ids", List.of(locationId), "status", "ACTIVE")));
            com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                    .uri("/v2/team-members/search")
                    .body(body)
                    .retrieve()
                    .body(com.fasterxml.jackson.databind.JsonNode.class));
            List<com.fasterxml.jackson.databind.JsonNode> out = new ArrayList<>();
            if (resp != null && resp.path("team_members").isArray()) resp.path("team_members").forEach(out::add);
            return out;
        });
    }

    /** Live (uncached) booking availability for services performed back to back, raw. */
    public List<com.fasterxml.jackson.databind.JsonNode> landingSearchAvailability(
            List<String> serviceVariationIds, List<String> teamMemberIds, String startAt, String endAt) {
        List<Map<String, Object>> segments = new ArrayList<>();
        for (String variationId : serviceVariationIds) {
            Map<String, Object> seg = new java.util.LinkedHashMap<>();
            seg.put("service_variation_id", variationId);
            if (teamMemberIds != null && !teamMemberIds.isEmpty()) {
                seg.put("team_member_id_filter", Map.of("any", teamMemberIds));
            }
            segments.add(seg);
        }
        Map<String, Object> body = Map.of("query", Map.of("filter", Map.of(
                "start_at_range", Map.of("start_at", startAt, "end_at", endAt),
                "location_id", locationId,
                "segment_filters", segments)));
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                .uri("/v2/bookings/availability/search")
                .body(body)
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        List<com.fasterxml.jackson.databind.JsonNode> out = new ArrayList<>();
        if (resp != null && resp.path("availabilities").isArray()) resp.path("availabilities").forEach(out::add);
        return out;
    }

    /** Mobile number of one team member as Square stores it (E.164 or free text), or null. */
    public String teamMemberPhone(String teamMemberId) {
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.get()
                .uri("/v2/team-members/{id}", teamMemberId)
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        if (resp == null) return null;
        String phone = resp.path("team_member").path("phone_number").asText(null);
        return phone == null || phone.isBlank() ? null : phone;
    }

    private List<TeamMember> searchTeamMembers(Object body) {
        TeamMemberSearchResponse resp = throttled(() -> http.post()
                .uri("/v2/team-members/search")
                .body(body)
                .retrieve()
                .body(TeamMemberSearchResponse.class));
        return resp == null || resp.teamMembers() == null ? List.of() : resp.teamMembers();
    }

    /** IANA timezone of the configured location (e.g. "America/Los_Angeles"), for local-day bucketing. */
    public String locationTimeZone() {
        return cached("locationTimeZone", Duration.ofHours(1), () -> {
            Location loc = location();
            return loc == null ? null : loc.timezone();
        });
    }

    /** The configured location's own record — used by the Square-connect flow to validate a
     * token/location pair (a bad token or wrong id fails this call) and capture merchantId in the
     * same round trip, not just to read the timezone. */
    public Location location() {
        return cached("location", Duration.ofHours(1), () -> {
            LocationResponse resp = throttled(() -> http.get()
                    .uri("/v2/locations/{id}", locationId)
                    .retrieve()
                    .body(LocationResponse.class));
            return resp == null ? null : resp.location();
        });
    }

    /**
     * Open appointment-slot start times for one team member + service variation in [start, end) —
     * the closest thing Square's API exposes to "is this provider generally open right now."
     * Square has no endpoint for a team member's regular hours or time-off directly (confirmed
     * against Square's own developer forum, 2026-09-10: "the ability to get the team member's
     * booking hours outside of SearchAvailability isn't currently available") — this, scoped to
     * one representative service (see {@code ProviderScheduleClosureAlertScheduler
     * #representativeServiceVariationId}), is the only available proxy.
     *
     * <p>Deliberately UNCACHED, unlike every other read in this class — the whole point of calling
     * this is a fresh read each poll to diff against the previous one; a cached stale answer would
     * silently defeat that.
     */
    public List<Instant> availableSlotStarts(String teamMemberId, String serviceVariationId, Instant start, Instant end) {
        Map<String, Object> body = Map.of("query", Map.of("filter", Map.of(
                "start_at_range", Map.of("start_at", start.toString(), "end_at", end.toString()),
                "location_id", locationId,
                "segment_filters", List.of(Map.of(
                        "service_variation_id", serviceVariationId,
                        "team_member_id_filter", Map.of("any", List.of(teamMemberId)))))));

        AvailabilitySearchResponse resp = throttled(() -> http.post()
                .uri("/v2/bookings/availability/search")
                .body(body)
                .retrieve()
                .body(AvailabilitySearchResponse.class));
        if (resp == null || resp.availabilities() == null) return List.of();
        return resp.availabilities().stream()
                .map(Availability::startAt)
                .filter(java.util.Objects::nonNull)
                .map(Instant::parse)
                .toList();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Availability(String startAt, String locationId, List<AppointmentSegment> appointmentSegments) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record AvailabilitySearchResponse(List<Availability> availabilities) {}

    /** Read-only introspection also supports personal access tokens. Never infer full calendar
     * visibility from a successful buyer-level ListBookings response. */
    public boolean hasCompleteScheduleBookingAccess() {
        return cached("scheduleReadScopes", Duration.ofMinutes(5), () -> {
            var response = throttled(() -> http.post().uri("/oauth2/token/status")
                    .body(Map.of()).retrieve().body(SquareScheduleData.TokenStatus.class));
            SquareScheduleData.requireSuccess(response, response == null ? null : response.errors());
            return response.scopes() != null && response.scopes().contains("APPOINTMENTS_ALL_READ");
        });
    }

    public String scheduleLocationId() { return locationId; }

    public SquareScheduleData.BusinessProfile scheduleBusinessProfile() {
        var response = throttled(() -> http.get().uri("/v2/bookings/business-booking-profile")
                .retrieve().body(SquareScheduleData.BusinessProfileResponse.class));
        SquareScheduleData.requireSuccess(response, response == null ? null : response.errors());
        if (response.businessBookingProfile() == null) throw new IllegalStateException("Missing booking profile");
        return response.businessBookingProfile();
    }

    public List<SquareScheduleData.TeamProfile> scheduleBookableTeamMembers() {
        List<SquareScheduleData.TeamProfile> all = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        String cursor = null;
        do {
            final String pageCursor = cursor;
            var response = throttled(() -> http.get().uri(builder -> {
                builder.path("/v2/bookings/team-member-booking-profiles")
                        .queryParam("location_id", locationId).queryParam("bookable_only", true)
                        .queryParam("limit", PAGE_LIMIT);
                if (pageCursor != null) builder.queryParam("cursor", pageCursor);
                return builder.build();
            }).retrieve().body(SquareScheduleData.TeamProfilesResponse.class));
            SquareScheduleData.requireSuccess(response, response == null ? null : response.errors());
            if (response.teamMemberBookingProfiles() != null) all.addAll(response.teamMemberBookingProfiles());
            cursor = validScheduleCursor(response.cursor(), seen);
        } while (cursor != null);
        return all.stream().filter(team -> Boolean.TRUE.equals(team.isBookable()))
                .peek(team -> {
                    if (team.teamMemberId() == null || team.teamMemberId().isBlank())
                        throw new IllegalStateException("Missing schedule team member ID");
                }).toList();
    }

    /** Catalog metadata is refreshed each poll; payroll catalog DTOs/caches remain unchanged. */
    public List<SquareScheduleData.Service> scheduleBookableServices() {
        List<SquareScheduleData.Service> services = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        String cursor = null;
        do {
            final String pageCursor = cursor;
            var response = throttled(() -> http.get().uri(builder -> {
                builder.path("/v2/catalog/list").queryParam("types", "ITEM");
                if (pageCursor != null) builder.queryParam("cursor", pageCursor);
                return builder.build();
            }).retrieve().body(SquareScheduleData.CatalogResponse.class));
            SquareScheduleData.requireSuccess(response, response == null ? null : response.errors());
            if (response.objects() != null) for (var item : response.objects()) {
                if (Boolean.TRUE.equals(item.isDeleted()) || !schedulePresentAtLocation(item)
                        || item.itemData() == null || Boolean.TRUE.equals(item.itemData().isArchived())
                        || item.itemData().variations() == null) continue;
                for (var variation : item.itemData().variations()) {
                    var data = variation.itemVariationData();
                    if (Boolean.TRUE.equals(variation.isDeleted()) || !schedulePresentAtLocation(variation)
                            || data == null || !Boolean.TRUE.equals(data.availableForBooking())
                            || data.serviceDuration() == null || data.serviceDuration() <= 0
                            || data.serviceDuration() % 60_000 != 0 || data.serviceDuration() > 1500L * 60_000
                            || variation.id() == null || variation.version() == null
                            || data.teamMemberIds() == null || data.teamMemberIds().isEmpty()) continue;
                    services.add(new SquareScheduleData.Service(variation.id(), variation.version(),
                            item.itemData().name(), Math.toIntExact(data.serviceDuration() / 60_000),
                            List.copyOf(data.teamMemberIds())));
                }
            }
            cursor = validScheduleCursor(response.cursor(), seen);
        } while (cursor != null);
        return List.copyOf(services);
    }

    private boolean schedulePresentAtLocation(SquareScheduleData.CatalogObject object) {
        if (object.presentAtAllLocations() == null || object.presentAtAllLocations())
            return object.absentAtLocationIds() == null || !object.absentAtLocationIds().contains(locationId);
        return object.presentAtLocationIds() != null && object.presentAtLocationIds().contains(locationId);
    }

    /** POST search is a read. A legitimate empty response is distinct from an error/null body. */
    public List<SquareScheduleData.Availability> scheduleAvailability(String teamMemberId, String serviceId,
                                                                     Instant start, Instant end) {
        if (Duration.between(start, end).compareTo(Duration.ofHours(24)) < 0)
            throw new IllegalArgumentException("Square availability search requires at least 24 hours");
        Map<String, Object> body = Map.of("query", Map.of("filter", Map.of(
                "start_at_range", Map.of("start_at", start.toString(), "end_at", end.toString()),
                "location_id", locationId, "segment_filters", List.of(Map.of(
                        "service_variation_id", serviceId,
                        "team_member_id_filter", Map.of("any", List.of(teamMemberId)))))));
        var response = throttled(() -> http.post().uri("/v2/bookings/availability/search")
                .body(body).retrieve().body(SquareScheduleData.AvailabilityResponse.class));
        SquareScheduleData.requireSuccess(response, response == null ? null : response.errors());
        return response.availabilities() == null ? List.of() : List.copyOf(response.availabilities());
    }

    /** Fresh seller-visible schedule data. Does not populate, invalidate or reuse payroll caches. */
    public List<SquareScheduleData.Booking> scheduleBookings(Instant start, Instant end) {
        Map<String, SquareScheduleData.Booking> all = new LinkedHashMap<>();
        for (Instant from = start; from.isBefore(end); ) {
            Instant to = from.plus(Duration.ofDays(30));
            if (to.isAfter(end)) to = end;
            final Instant windowStart = from;
            final Instant windowEnd = to;
            java.util.Set<String> seen = new java.util.HashSet<>();
            String cursor = null;
            do {
                final String pageCursor = cursor;
                var response = throttled(() -> http.get().uri(builder -> {
                    builder.path("/v2/bookings").queryParam("location_id", locationId)
                            .queryParam("start_at_min", windowStart.toString())
                            .queryParam("start_at_max", windowEnd.toString()).queryParam("limit", PAGE_LIMIT);
                    if (pageCursor != null) builder.queryParam("cursor", pageCursor);
                    return builder.build();
                }).retrieve().body(SquareScheduleData.BookingsResponse.class));
                SquareScheduleData.requireSuccess(response, response == null ? null : response.errors());
                if (response.bookings() != null) for (var booking : response.bookings()) {
                    if (booking.id() == null || !locationId.equals(booking.locationId()))
                        throw new IllegalStateException("Invalid schedule booking identity/location");
                    all.put(booking.id(), booking);
                }
                cursor = validScheduleCursor(response.cursor(), seen);
            } while (cursor != null);
            from = to;
        }
        return List.copyOf(all.values());
    }

    private static String validScheduleCursor(String cursor, java.util.Set<String> seen) {
        if (cursor == null || cursor.isBlank()) return null;
        if (!seen.add(cursor) || seen.size() > 1000)
            throw new IllegalStateException("Incomplete Square schedule pagination");
        return cursor;
    }

    /**
     * All bookings whose start falls in [start, end), following pagination. The Bookings API caps a
     * single query at 31 days, so the range is fetched in &le;30-day chunks and de-duplicated by id.
     */
    public List<Booking> bookings(Instant start, Instant end) {
        return cached("bookings:" + start + ":" + end, Duration.ofMinutes(10), () -> {
            Map<String, Booking> byId = new LinkedHashMap<>();
            Instant windowStart = start;
            while (windowStart.isBefore(end)) {
                Instant windowEnd = windowStart.plus(Duration.ofDays(30));
                if (windowEnd.isAfter(end)) windowEnd = end;
                for (Booking b : bookingsWindow(windowStart, windowEnd)) byId.putIfAbsent(b.id(), b);
                windowStart = windowEnd;
            }
            return new ArrayList<>(byId.values());
        });
    }

    private List<Booking> bookingsWindow(Instant start, Instant end) {
        List<Booking> all = new ArrayList<>();
        String cursor = null;
        do {
            final String c = cursor;
            BookingsListResponse resp = throttled(() -> http.get()
                    .uri(b -> {
                        b.path("/v2/bookings")
                                .queryParam("location_id", locationId)
                                .queryParam("start_at_min", start.toString())
                                .queryParam("start_at_max", end.toString())
                                .queryParam("limit", PAGE_LIMIT);
                        if (c != null) b.queryParam("cursor", c);
                        return b.build();
                    })
                    .retrieve()
                    .body(BookingsListResponse.class));
            if (resp != null && resp.bookings() != null) all.addAll(resp.bookings());
            cursor = resp == null ? null : resp.cursor();
        } while (cursor != null && !cursor.isBlank());
        return all;
    }

    /** How far past "now" to keep looking for a customer's upcoming bookings — a nail salon's
     * scheduling horizon rarely runs longer than this. */
    private static final Duration FUTURE_BOOKING_HORIZON = Duration.ofDays(180);

    /** Every booking (past and upcoming) for one Square customer, most recent first, from
     * {@code since} through {@link #FUTURE_BOOKING_HORIZON} past now.
     *
     * <p>{@code since} is required, not optional: Square's {@code GET /v2/bookings} silently
     * defaults to "now onward" when {@code start_at_min}/{@code start_at_max} are omitted — it
     * does NOT return full history. (Confirmed directly against Square's production API: a
     * customer_id-filtered query with no date bound returned zero bookings for a customer who, in
     * fact, had two — both already in the past.) Passing an explicit bound, chunked into
     * &le;30-day windows the same way {@link #bookings(Instant, Instant)} already does for the
     * location-wide query, is the only way to actually see completed/cancelled/no-show history.
     *
     * <p>Short TTL: called lazily per-contact from the marketing Contacts page, not in a hot path,
     * but still worth not re-fetching on every render while that page is open.
     */
    public List<Booking> bookingsForCustomer(String customerId, Instant since) {
        if (customerId == null || customerId.isBlank()) return List.of();
        Instant end = Instant.now().plus(FUTURE_BOOKING_HORIZON);
        Instant start = since.isAfter(end) ? end : since;
        return cached("bookingsForCustomer:" + customerId + ":" + start, Duration.ofMinutes(2), () -> {
            List<Instant> windowStarts = new ArrayList<>();
            Instant windowStart = start;
            while (windowStart.isBefore(end)) {
                windowStarts.add(windowStart);
                windowStart = windowStart.plus(Duration.ofDays(30));
            }
            // Each window is its own blocking Square HTTP call, and a customer whose lead is a
            // few months old can need a dozen-plus of them (see the class doc above) — fanning
            // them out on virtual threads instead of one at a time is what keeps the Contacts/
            // Analytics/Overview pages from taking many seconds to load per contact.
            Map<String, Booking> byId = new LinkedHashMap<>();
            try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                List<java.util.concurrent.Future<List<Booking>>> futures = windowStarts.stream()
                        .map(ws -> executor.submit(() -> {
                            Instant we = ws.plus(Duration.ofDays(30));
                            return bookingsForCustomerWindow(customerId, ws, we.isAfter(end) ? end : we);
                        }))
                        .toList();
                for (var future : futures) {
                    for (Booking b : awaitBookingsOrEmpty(customerId, future)) byId.putIfAbsent(b.id(), b);
                }
            }
            List<Booking> all = new ArrayList<>(byId.values());
            all.sort((a, b) -> {
                if (a.startAt() == null) return 1;
                if (b.startAt() == null) return -1;
                return b.startAt().compareTo(a.startAt());
            });
            return all;
        });
    }

    /** Waits for one booking-history window's fetch. A window that fails outright (e.g. a Square
     * rate-limit error that survives the {@link #throttled} gate) degrades to "no bookings from
     * this window" rather than failing the customer's entire booking history — the other windows'
     * results are still returned. Trade-off: if the *oldest* window happens to be the one that
     * fails, a customer's true earliest booking could be missed, which could misclassify them as
     * fresher than they really are in {@code MarketingAnalyticsService.isFresh}. That's judged an
     * acceptable, rare, non-systematic risk against the alternative — one failed window taking down
     * the whole response for every customer on the page. Interruption (shutdown, not a Square
     * error) still fails fast.
     */
    private static List<Booking> awaitBookingsOrEmpty(String customerId, java.util.concurrent.Future<List<Booking>> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (java.util.concurrent.ExecutionException e) {
            log.warn("Failed to fetch one booking-history window for customer {}; returning partial history", customerId, e.getCause());
            return List.of();
        }
    }

    private List<Booking> bookingsForCustomerWindow(String customerId, Instant start, Instant end) {
        List<Booking> all = new ArrayList<>();
        String cursor = null;
        do {
            final String c = cursor;
            BookingsListResponse resp = throttled(() -> http.get()
                    .uri(b -> {
                        b.path("/v2/bookings")
                                .queryParam("location_id", locationId)
                                .queryParam("customer_id", customerId)
                                .queryParam("start_at_min", start.toString())
                                .queryParam("start_at_max", end.toString())
                                .queryParam("limit", PAGE_LIMIT);
                        if (c != null) b.queryParam("cursor", c);
                        return b.build();
                    })
                    .retrieve()
                    .body(BookingsListResponse.class));
            if (resp != null && resp.bookings() != null) all.addAll(resp.bookings());
            cursor = resp == null ? null : resp.cursor();
        } while (cursor != null && !cursor.isBlank());
        return all;
    }

    /** One booking's current state straight from Square, never cached: for a caller about to
     * act on a future appointment (e.g. a pre-visit email) that must not trust a possibly missed
     * webhook. Empty if Square no longer has the booking. */
    public java.util.Optional<Booking> retrieveBooking(String bookingId) {
        try {
            BookingResponse resp = throttled(() -> http.get()
                    .uri("/v2/bookings/{id}", bookingId)
                    .retrieve()
                    .body(BookingResponse.class));
            return java.util.Optional.ofNullable(resp).map(BookingResponse::booking);
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return java.util.Optional.empty();
        }
    }

    /** Completed orders closed in [start, end) for the configured location, following pagination. */
    public List<Order> completedOrders(Instant start, Instant end) {
        return cached("orders:" + start + ":" + end, Duration.ofMinutes(10), () -> completedOrdersUncached(start, end));
    }

    private List<Order> completedOrdersUncached(Instant start, Instant end) {
        List<Order> all = new ArrayList<>();
        String cursor = null;
        do {
            Map<String, Object> body = new HashMap<>();
            body.put("location_ids", List.of(locationId));
            body.put("limit", PAGE_LIMIT);
            if (cursor != null) body.put("cursor", cursor);
            body.put("query", Map.of(
                    "filter", Map.of(
                            "date_time_filter", Map.of("closed_at",
                                    Map.of("start_at", start.toString(), "end_at", end.toString())),
                            "state_filter", Map.of("states", List.of("COMPLETED"))),
                    "sort", Map.of("sort_field", "CLOSED_AT", "sort_order", "ASC")));

            OrderSearchResponse resp = throttled(() -> http.post()
                    .uri("/v2/orders/search")
                    .body(body)
                    .retrieve()
                    .body(OrderSearchResponse.class));
            if (resp != null && resp.orders() != null) all.addAll(resp.orders());
            cursor = resp == null ? null : resp.cursor();
        } while (cursor != null && !cursor.isBlank());
        return all;
    }

    /**
     * Payments recorded in [start, end) for the configured location, following pagination — including
     * any payment not linked to an Order (e.g. a card charged directly against a customer's card on
     * file from their profile, bypassing the booking checkout flow). The Orders API never sees these;
     * this is the only Square read that does. Used to detect "orphan" payments the order-based
     * reconciliation in {@link SquareMonthAggregator} would otherwise silently miss — see
     * {@code openspec/changes/multi-tenant-salon-platform/} P0 payment-accounting findings.
     */
    public List<Payment> payments(Instant start, Instant end) {
        return cached("payments:" + start + ":" + end, Duration.ofMinutes(10), () -> paymentsUncached(start, end));
    }

    private List<Payment> paymentsUncached(Instant start, Instant end) {
        List<Payment> all = new ArrayList<>();
        String cursor = null;
        do {
            final String c = cursor;
            PaymentsListResponse resp = throttled(() -> http.get()
                    .uri(b -> {
                        b.path("/v2/payments")
                                .queryParam("location_id", locationId)
                                .queryParam("begin_time", start.toString())
                                .queryParam("end_time", end.toString())
                                .queryParam("sort_order", "ASC")
                                .queryParam("limit", PAGE_LIMIT);
                        if (c != null) b.queryParam("cursor", c);
                        return b.build();
                    })
                    .retrieve()
                    .body(PaymentsListResponse.class));
            if (resp != null && resp.payments() != null) all.addAll(resp.payments());
            cursor = resp == null ? null : resp.cursor();
        } while (cursor != null && !cursor.isBlank());
        return all;
    }

    /** Catalog list price per service-variation id, for the price-cutoff counting. */
    public Map<String, BigDecimal> catalogPrices(Collection<String> variationIds) {
        return perIdCached("catalogPrice:", variationIds, this::fetchCatalogPricesLive);
    }

    private Map<String, BigDecimal> fetchCatalogPricesLive(List<String> ids) {
        {
            Map<String, BigDecimal> prices = new HashMap<>();
            CatalogBatchRetrieveResponse resp = throttled(() -> http.post()
                    .uri("/v2/catalog/batch-retrieve")
                    .body(Map.of("object_ids", ids))
                    .retrieve()
                    .body(CatalogBatchRetrieveResponse.class));
            if (resp == null || resp.objects() == null) return prices;
            for (CatalogObject obj : resp.objects()) {
                if (obj.itemVariationData() != null && obj.itemVariationData().priceMoney() != null) {
                    prices.put(obj.id(), toDollars(obj.itemVariationData().priceMoney()));
                }
            }
            return prices;
        }
    }

    /** Cache per catalog id rather than per requested set (2026-10-12): Marketing Contacts asks for
     * each contact's own mix of variation ids, so a whole-set cache key almost never hit and every
     * contact cost two live batch-retrieves (~14s cold for ~275 contacts). Now only ids not cached
     * in the last 10 minutes are fetched, in one call. An id Square returns nothing for is cached
     * as "none" too, so it isn't re-requested every time. */
    private <V> Map<String, V> perIdCached(String prefix, Collection<String> variationIds,
                                           java.util.function.Function<List<String>, Map<String, V>> fetchLive) {
        List<String> ids = variationIds.stream().filter(id -> id != null && !id.isBlank()).distinct().sorted().toList();
        Map<String, V> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        long now = System.nanoTime();
        List<String> missing = new ArrayList<>();
        for (String id : ids) {
            Cached<?> c = cache.get(prefix + id);
            if (c != null && c.expiresAtNanos() > now) {
                @SuppressWarnings("unchecked") java.util.Optional<V> v = (java.util.Optional<V>) c.value();
                v.ifPresent(value -> out.put(id, value));
            } else {
                missing.add(id);
            }
        }
        if (!missing.isEmpty()) {
            Map<String, V> fetched = fetchLive.apply(missing);
            long expires = System.nanoTime() + Duration.ofMinutes(10).toNanos();
            for (String id : missing) {
                V v = fetched.get(id);
                cache.put(prefix + id, new Cached<>(java.util.Optional.ofNullable(v), expires));
                if (v != null) out.put(id, v);
            }
            lastFetchAt = Instant.now();
        }
        return out;
    }

    /**
     * Display name per service-variation id, formatted for human reading. Combines the parent
     * item name with the variation name when both exist (e.g. {@code "Pedicure · Nail Artist"}),
     * which is much more useful for triage than just the variation name. Falls back gracefully if
     * either side is missing or generic.
     */
    public Map<String, String> catalogNames(Collection<String> variationIds) {
        return perIdCached("catalogName:", variationIds, this::fetchCatalogNamesLive);
    }

    private Map<String, String> fetchCatalogNamesLive(List<String> ids) {
        {
            Map<String, String> names = new HashMap<>();
            CatalogBatchRetrieveResponse resp = throttled(() -> http.post()
                    .uri("/v2/catalog/batch-retrieve")
                    // include_related_objects=true returns the parent items alongside the requested
                    // variations in `related_objects` — one HTTP call instead of two.
                    .body(Map.of("object_ids", ids, "include_related_objects", true))
                    .retrieve()
                    .body(CatalogBatchRetrieveResponse.class));
            if (resp == null || resp.objects() == null) return names;

            // Build itemId → item name map from related_objects.
            Map<String, String> itemNames = new HashMap<>();
            if (resp.relatedObjects() != null) {
                for (CatalogObject obj : resp.relatedObjects()) {
                    if (obj.itemData() != null && obj.itemData().name() != null) {
                        itemNames.put(obj.id(), obj.itemData().name());
                    }
                }
            }

            for (CatalogObject obj : resp.objects()) {
                if (obj.itemVariationData() == null) continue;
                String varName = obj.itemVariationData().name();
                String itemName = obj.itemVariationData().itemId() == null
                        ? null
                        : itemNames.get(obj.itemVariationData().itemId());
                String combined = combineCatalogName(itemName, varName);
                if (combined != null) names.put(obj.id(), combined);
            }
            return names;
        }
    }

    /**
     * Format a parent-item + variation name pair for display. Skips redundant pieces:
     * if the variation is a generic placeholder (e.g. "Regular") we just show the item name;
     * if the two are the same we don't duplicate; if one is missing we show the other.
     */
    static String combineCatalogName(String itemName, String variationName) {
        boolean hasItem = itemName != null && !itemName.isBlank();
        boolean hasVar = variationName != null && !variationName.isBlank();
        if (!hasItem && !hasVar) return null;
        if (!hasItem) return variationName.trim();
        if (!hasVar) return itemName.trim();
        String i = itemName.trim();
        String v = variationName.trim();
        if (i.equalsIgnoreCase(v)) return i;
        String vLower = v.toLowerCase(java.util.Locale.US);
        // Square's default variation name is "Regular" when the salon didn't customize it —
        // surfacing that adds no information, so we suppress it.
        if (vLower.equals("regular") || vLower.equals("standard") || vLower.equals("default")) return i;
        return i + " · " + v;
    }

    /** One bookable service-variation, as offered to an owner picking it from a search box — the
     * variation id is what actually needs storing (it's what an order line item/{@code
     * AttributedService} carries), never the parent item id, which looks similar but never matches
     * anything downstream. See {@code ServiceLifecycleRoleController}. {@code dashboardUrl} opens
     * this exact item in the Square Seller Dashboard so the owner can check it before picking —
     * added live 2026-08-25 after an owner spotted a same-named duplicate in search results and
     * had no way to tell which one was real without this. */
    public record CatalogSearchResult(String variationId, String displayName, String dashboardUrl) {}

    /**
     * Every catalog item's variations that are actually present at this business's own {@link
     * #locationId}, matched by a case-insensitive substring against the combined item+variation
     * display name — lets an owner type "touch" or "color booster" and pick a real service instead
     * of hand-copying an opaque Square id (which a human can't tell apart from that item's own,
     * structurally similar but never-matching, parent item id — see {@link CatalogSearchResult}'s
     * own doc; found live 2026-08-24, a first pass at this feature had an owner-supplied item id
     * stored where a variation id belonged).
     *
     * <p>The location filter (added 2026-08-25, same incident as the doc above) matters because
     * {@code /v2/catalog/list} returns every catalog item on the whole Square seller account, not
     * just this location's — a seller with old/inactive locations under the same account (confirmed
     * live: two inactive legacy PMU locations alongside this one active one) gets every one of
     * those locations' items back too, including same-named near-duplicates of real, current items
     * (an owner searching "lips" saw "Lips 3D Effect Technique" twice — one real, one a stale
     * duplicate from an inactive location last touched months earlier). See
     * {@link #isPresentAtLocation}.
     *
     * <p>Full item list is cached process-wide for 10 minutes (same TTL as {@link #catalogNames})
     * so repeated searches while typing don't each re-page the whole catalog.
     */
    public List<CatalogSearchResult> searchCatalogItemVariations(String query, int limit) {
        String q = query == null ? "" : query.trim().toLowerCase(java.util.Locale.US);
        if (q.isBlank()) return List.of();
        List<CatalogObject> items = cached("catalogListItems", Duration.ofMinutes(10), this::catalogListItemsUncached);

        List<CatalogSearchResult> results = new ArrayList<>();
        for (CatalogObject item : items) {
            if (item.itemData() == null || item.itemData().variations() == null) continue;
            if (!isPresentAtLocation(item, locationId)) continue;
            String itemName = item.itemData().name();
            for (CatalogObject variation : item.itemData().variations()) {
                if (variation.itemVariationData() == null || variation.id() == null) continue;
                if (!isPresentAtLocation(variation, locationId)) continue;
                String combined = combineCatalogName(itemName, variation.itemVariationData().name());
                String display = combined != null ? combined : itemName;
                if (display == null) continue;
                if (display.toLowerCase(java.util.Locale.US).contains(q)) {
                    results.add(new CatalogSearchResult(variation.id(), display, dashboardUrl(item.id())));
                }
                if (results.size() >= limit) return results;
            }
        }
        return results;
    }

    /** {@code presentAtAllLocations == null} is treated as {@code true} — Square's own default
     * when the field is simply absent from a response, same fail-open reading the JSON schema
     * implies (every real object this codebase has seen sets it explicitly, but nothing guarantees
     * that forever). */
    static boolean isPresentAtLocation(CatalogObject obj, String locationId) {
        boolean presentAll = obj.presentAtAllLocations() == null || obj.presentAtAllLocations();
        if (presentAll) {
            List<String> absent = obj.absentAtLocationIds();
            return absent == null || !absent.contains(locationId);
        }
        List<String> present = obj.presentAtLocationIds();
        return present != null && present.contains(locationId);
    }

    private static String dashboardUrl(String itemId) {
        // "/items/services/" (not "/items/library/") is the real path for a service item's own
        // detail page — confirmed against the owner's actual dashboard 2026-08-25.
        return "https://app.squareup.com/dashboard/items/services/" + itemId;
    }

    private List<CatalogObject> catalogListItemsUncached() {
        List<CatalogObject> all = new ArrayList<>();
        String cursor = null;
        do {
            final String c = cursor;
            CatalogListResponse resp = throttled(() -> http.get()
                    .uri(b -> {
                        b.path("/v2/catalog/list").queryParam("types", "ITEM");
                        if (c != null) b.queryParam("cursor", c);
                        return b.build();
                    })
                    .retrieve()
                    .body(CatalogListResponse.class));
            if (resp != null && resp.objects() != null) all.addAll(resp.objects());
            cursor = resp == null ? null : resp.cursor();
        } while (cursor != null && !cursor.isBlank());
        return all;
    }

    // Square's bulk-retrieve-customers endpoint 404s on this account, so customers are fetched one GET
    // each — but cached (names/creation dates never change) and the misses fetched in parallel, so a
    // month's worth of customers only ever costs one round of lookups. A sentinel "not found" Customer
    // (all-null fields) is cached too, so a bad id isn't refetched forever.
    //
    // Passed in via the constructor (not a field initializer) so SquareClientProvider can hand every
    // rebuilt SquareClient for a business the SAME map — otherwise this cache (and the "one round of
    // lookups" guarantee above) got silently thrown away and rebuilt from scratch every time the
    // provider's own 30-minute credential-rotation TTL rebuilt the client, which is exactly what a
    // real 2026-08-29 production report page still being slow after the Phase 2 mirror cutover
    // turned out to be: bookings/orders/payments came from the mirror in milliseconds, but
    // canonicalCustomerIds/customerNames still fetched every distinct customer of the month live,
    // once per rebuild, since this cache kept resetting underneath them.
    private static final Customer NOT_FOUND = new Customer(null, null, null, null, null, null, null);
    private final Map<String, Customer> customerCache;

    // package-private: used by SquareClientProviderTest to confirm two rebuilt clients for the
    // same business share the same underlying cache instance, not just equal-by-value copies.
    Map<String, Customer> customerCacheForTesting() {
        return customerCache;
    }

    /** Display names for the given customer ids. Best-effort, cached; blanks for any we can't resolve. */
    public Map<String, String> customerNames(Collection<String> customerIds) {
        Map<String, String> names = new HashMap<>();
        for (var e : fetchCustomers(customerIds).entrySet()) {
            String n = e.getValue().fullName();
            if (!n.isEmpty()) names.put(e.getKey(), n);
        }
        return names;
    }

    /** Given (first) names only — never concatenated with family name, unlike {@link
     * #customerNames}. Use this, not {@code customerNames}, anywhere the result can feed a
     * customer-facing message (an SMS greeting should always read "Hi Jane," never "Hi Jane
     * Smith,") — see CheckoutReviewTriggerService. Best-effort, cached; missing for any we can't
     * resolve. */
    public Map<String, String> customerGivenNames(Collection<String> customerIds) {
        Map<String, String> names = new HashMap<>();
        for (var e : fetchCustomers(customerIds).entrySet()) {
            String n = e.getValue().givenName();
            if (n != null && !n.isBlank()) names.put(e.getKey(), n);
        }
        return names;
    }

    /** Family (last) names only, for display purposes (e.g. the Messages conversation list) —
     * never used for an SMS greeting. Best-effort, cached; missing for any we can't resolve. */
    public Map<String, String> customerFamilyNames(Collection<String> customerIds) {
        Map<String, String> names = new HashMap<>();
        for (var e : fetchCustomers(customerIds).entrySet()) {
            String n = e.getValue().familyName();
            if (n != null && !n.isBlank()) names.put(e.getKey(), n);
        }
        return names;
    }

    /** When each customer's Square record was created. Best-effort, cached; missing for any we can't
     * resolve — used to tell a brand-new-to-Square customer from one who already existed before
     * coming back through an ad.
     */
    public Map<String, Instant> customerCreatedAts(Collection<String> customerIds) {
        Map<String, Instant> createdAts = new HashMap<>();
        for (var e : fetchCustomers(customerIds).entrySet()) {
            if (e.getValue().createdAt() == null) continue;
            try {
                createdAts.put(e.getKey(), Instant.parse(e.getValue().createdAt()));
            } catch (java.time.format.DateTimeParseException ignored) {
                // unparseable — leave this customer out rather than guess
            }
        }
        return createdAts;
    }

    /**
     * Resolves each given Square customer id to its current, canonical id. Square can silently merge
     * two duplicate customer profiles (e.g. one created via online booking, one created at the
     * register) into one surviving record; {@code GET /v2/customers/{id}} transparently redirects
     * through any such merge and returns the surviving profile (whose own {@code id} may differ from
     * the id requested). An already-written Booking or Order keeps whichever id was current at the
     * time it was created, so the very same real customer's booking and paid order can carry two
     * different, permanently un-equal ids. Resolving both through this once, up front, makes any
     * customerId-keyed matching downstream immune to that split. Best-effort: an id we can't resolve
     * maps to itself.
     */
    public Map<String, String> canonicalCustomerIds(Collection<String> customerIds) {
        Map<String, String> canonical = new HashMap<>();
        for (var e : fetchCustomers(customerIds).entrySet()) {
            String cid = e.getValue().id();
            canonical.put(e.getKey(), cid != null && !cid.isBlank() ? cid : e.getKey());
        }
        return canonical;
    }

    /** One customer straight from Square (cached), for callers that cannot wait for the mirror. */
    public java.util.Optional<Customer> customerById(String customerId) {
        if (customerId == null || customerId.isBlank()) return java.util.Optional.empty();
        return java.util.Optional.ofNullable(fetchCustomers(List.of(customerId)).get(customerId));
    }

    private Map<String, Customer> fetchCustomers(Collection<String> customerIds) {
        List<String> ids = customerIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        List<String> missing = ids.stream().filter(id -> !customerCache.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            missing.parallelStream().forEach(id -> customerCache.put(id, fetchCustomer(id).orElse(NOT_FOUND)));
        }
        Map<String, Customer> out = new HashMap<>();
        for (String id : ids) {
            Customer c = customerCache.get(id);
            if (c != null && c != NOT_FOUND) out.put(id, c);
        }
        return out;
    }

    /**
     * Customers whose name contains {@code query} (case-insensitive). The Customers API has no name
     * search, so we page the whole directory and filter client-side, returning up to 25 matches.
     * (The page bound is only a safety net for a pathological directory; see the loop.)
     */
    public List<Customer> searchCustomers(String query) {
        String q = query == null ? "" : query.trim().toLowerCase();
        if (q.isEmpty()) return List.of();
        List<Customer> matches = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            final String c = cursor;
            CustomersListResponse resp = throttled(() -> http.get()
                    .uri(b -> {
                        b.path("/v2/customers").queryParam("limit", 100);
                        if (c != null) b.queryParam("cursor", c);
                        return b.build();
                    })
                    .retrieve()
                    .body(CustomersListResponse.class));
            if (resp != null && resp.customers() != null) {
                for (Customer cust : resp.customers()) {
                    String name = ((cust.givenName() == null ? "" : cust.givenName()) + " "
                            + (cust.familyName() == null ? "" : cust.familyName())).trim();
                    if (name.toLowerCase().contains(q)) matches.add(cust);
                    if (matches.size() >= 25) return matches;
                }
            }
            cursor = resp == null ? null : resp.cursor();
            // Scan the whole customer directory (the Customers API has no name filter, so we list +
            // match client-side). Stops early once 25 matches are found; the page bound is just a
            // safety net against a pathological directory (100 pages = 10,000 customers).
        } while (cursor != null && !cursor.isBlank() && ++pages < 100);
        return matches;
    }

    /** Every customer in the account's directory, unfiltered — the full-directory backfill/re-sync
     * {@code SquareCustomerMirrorIngestService} needs (Phase 3). Unlike {@link #searchCustomers},
     * never filters by name and never stops early; same page-bound safety net (100 pages = 10,000
     * customers) against a pathological directory. */
    public List<Customer> listAllCustomers() {
        List<Customer> all = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            final String c = cursor;
            CustomersListResponse resp = throttled(() -> http.get()
                    .uri(b -> {
                        b.path("/v2/customers").queryParam("limit", 100);
                        if (c != null) b.queryParam("cursor", c);
                        return b.build();
                    })
                    .retrieve()
                    .body(CustomersListResponse.class));
            if (resp != null && resp.customers() != null) all.addAll(resp.customers());
            cursor = resp == null ? null : resp.cursor();
        } while (cursor != null && !cursor.isBlank() && ++pages < 100);
        return all;
    }

    /**
     * Customer ids Square has on file for a phone number, via an exact-match search. A contact's
     * originally-linked square_customer_id can go stale — e.g. a follow-up appointment booked by
     * phone gets matched or created against a *different* Square profile for the same person — so
     * this is how the marketing analytics fresh/upcoming logic finds appointments under a profile
     * other than the one first captured, without re-scanning the whole customer directory.
     * Short-TTL cached like the rest of this client's reads.
     */
    public List<String> customerIdsForPhone(String phoneNumber) {
        String normalized = normalizePhone(phoneNumber);
        if (normalized == null) return List.of();
        return cached("customerIdsForPhone:" + normalized, Duration.ofMinutes(5), () -> {
            Map<String, Object> body = Map.of(
                    "query", Map.of("filter", Map.of("phone_number", Map.of("exact", normalized))));
            CustomersSearchResponse resp = throttled(() -> http.post()
                    .uri("/v2/customers/search")
                    .body(body)
                    .retrieve()
                    .body(CustomersSearchResponse.class));
            if (resp == null || resp.customers() == null) return List.<String>of();
            return resp.customers().stream().map(Customer::id).toList();
        });
    }

    /** Best-effort US phone normalization to Square's expected E.164 form; null if unrecognizable.
     * Package-visible (not private) so {@code SquareCustomerMirrorIngestService} normalizes a
     * customer's phone the exact same way before storing it — a mismatch here would mean a mirror
     * lookup by phone silently never matches the row this ingested. */
    static String normalizePhone(String raw) {
        if (raw == null) return null;
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.length() == 10) return "+1" + digits;
        if (digits.length() == 11 && digits.startsWith("1")) return "+" + digits;
        return null;
    }

    /** Invoices issued to a customer (most recent first), for picking the prepaid invoice. */
    public List<Invoice> invoicesForCustomer(String customerId) {
        if (customerId == null || customerId.isBlank()) return List.of();
        Map<String, Object> body = Map.of(
                "query", Map.of(
                        "filter", Map.of("location_ids", List.of(locationId),
                                "customer_ids", List.of(customerId)),
                        "sort", Map.of("field", "INVOICE_SORT_DATE", "order", "DESC")),
                "limit", 100);
        InvoiceSearchResponse resp = throttled(() -> http.post()
                .uri("/v2/invoices/search")
                .body(body)
                .retrieve()
                .body(InvoiceSearchResponse.class));
        return resp == null || resp.invoices() == null ? List.of() : resp.invoices();
    }

    // ---- deposit invoices (PMU): the same order + invoice the managers make by hand in Square ----

    private static final com.fasterxml.jackson.databind.ObjectMapper RAW = new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * The catalog variation of the "Deposit" item priced exactly {@code cents}, when the account has one. The PMU
     * account keeps one Deposit item per price ($20, $50, $100, $200, $300, $400), all appointment services, so the
     * search must ask for that product type too. Cached for ten minutes.
     */
    public java.util.Optional<String> depositVariationFor(long cents) {
        if (depositVariations == null || System.currentTimeMillis() - depositVariationsAt > 600_000) {
            Map<Long, String> found = new HashMap<>();
            com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                    .uri("/v2/catalog/search-catalog-items")
                    .body(Map.of("text_filter", "Deposit", "product_types", List.of("REGULAR", "APPOINTMENTS_SERVICE"), "limit", 50))
                    .retrieve()
                    .body(com.fasterxml.jackson.databind.JsonNode.class));
            if (resp != null) {
                for (com.fasterxml.jackson.databind.JsonNode item : resp.path("items")) {
                    com.fasterxml.jackson.databind.JsonNode data = item.path("item_data");
                    if (!"Deposit".equalsIgnoreCase(data.path("name").asText().trim()) || data.path("is_archived").asBoolean(false)) continue;
                    if (!item.path("present_at_all_locations").asBoolean(false)) {
                        boolean here = false;
                        for (com.fasterxml.jackson.databind.JsonNode l : item.path("present_at_location_ids")) here |= locationId.equals(l.asText());
                        if (!here) continue;
                    }
                    for (com.fasterxml.jackson.databind.JsonNode v : data.path("variations")) {
                        com.fasterxml.jackson.databind.JsonNode vd = v.path("item_variation_data");
                        if (!"FIXED_PRICING".equals(vd.path("pricing_type").asText())) continue;
                        found.putIfAbsent(vd.path("price_money").path("amount").asLong(-1), v.path("id").asText());
                    }
                }
            }
            depositVariations = found;
            depositVariationsAt = System.currentTimeMillis();
        }
        return java.util.Optional.ofNullable(depositVariations.get(cents));
    }

    private volatile Map<Long, String> depositVariations;
    private volatile long depositVariationsAt;

    /** An order with the one deposit line: the catalog Deposit item of that price when there is one, otherwise a line
     * named "Deposit" at the given price. */
    public String createDepositOrder(String customerId, String variationId, long cents, String idempotencyKey) {
        Map<String, Object> line = new LinkedHashMap<>();
        if (variationId != null) {
            line.put("catalog_object_id", variationId);
        } else {
            line.put("name", "Deposit");
            line.put("base_price_money", Map.of("amount", cents, "currency", "USD"));
        }
        line.put("quantity", "1");
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("location_id", locationId);
        order.put("customer_id", customerId);
        order.put("line_items", List.of(line));
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                .uri("/v2/orders")
                .body(Map.of("idempotency_key", idempotencyKey, "order", order))
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        String id = resp == null ? null : resp.path("order").path("id").asText(null);
        if (id == null) throw new IllegalStateException("Square did not return an order id");
        return id;
    }

    /** A draft invoice by email for the order, due on {@code dueDate}, payable by card or bank, with Square's own
     * reminders to the client one and three days after the due date. Not sent until {@link #publishInvoice}. */
    public DepositInvoice createInvoice(String orderId, String customerId, java.time.LocalDate dueDate, String idempotencyKey) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("request_type", "BALANCE");
        request.put("due_date", dueDate.toString());
        request.put("tipping_enabled", false);
        request.put("reminders", List.of(Map.of("relative_scheduled_days", 1), Map.of("relative_scheduled_days", 3)));
        Map<String, Object> methods = new LinkedHashMap<>();
        methods.put("card", true);
        methods.put("bank_account", true);
        methods.put("square_gift_card", false);
        methods.put("buy_now_pay_later", false);
        methods.put("cash_app_pay", false);
        Map<String, Object> invoice = new LinkedHashMap<>();
        invoice.put("location_id", locationId);
        invoice.put("order_id", orderId);
        invoice.put("primary_recipient", Map.of("customer_id", customerId));
        invoice.put("payment_requests", List.of(request));
        invoice.put("delivery_method", "EMAIL");
        invoice.put("accepted_payment_methods", methods);
        invoice.put("title", "Deposit");
        invoice.put("description", "We appreciate your business.");
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                .uri("/v2/invoices")
                .body(Map.of("idempotency_key", idempotencyKey, "invoice", invoice))
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        if (resp == null || resp.path("invoice").isMissingNode()) throw new IllegalStateException("Square did not return an invoice");
        return DepositInvoice.from(resp.path("invoice"));
    }

    /** Sends the draft invoice to the client by email. */
    public DepositInvoice publishInvoice(String invoiceId, int version, String idempotencyKey) {
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                .uri("/v2/invoices/{id}/publish", invoiceId)
                .body(Map.of("version", version, "idempotency_key", idempotencyKey))
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        if (resp == null || resp.path("invoice").isMissingNode()) throw new IllegalStateException("Square did not confirm the invoice");
        return DepositInvoice.from(resp.path("invoice"));
    }

    public DepositInvoice cancelInvoice(String invoiceId, int version) {
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                .uri("/v2/invoices/{id}/cancel", invoiceId)
                .body(Map.of("version", version))
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        if (resp == null || resp.path("invoice").isMissingNode()) throw new IllegalStateException("Square did not confirm the cancellation");
        return DepositInvoice.from(resp.path("invoice"));
    }

    public java.util.Optional<DepositInvoice> invoiceById(String invoiceId) {
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.get()
                .uri("/v2/invoices/{id}", invoiceId)
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        return resp == null || resp.path("invoice").isMissingNode()
                ? java.util.Optional.empty() : java.util.Optional.of(DepositInvoice.from(resp.path("invoice")));
    }

    /** Recent invoices of the location (newest first, up to 100) in the shape the deposit screens use. */
    public List<DepositInvoice> recentDepositInvoices() {
        return searchDepositInvoices(Map.of("location_ids", List.of(locationId)));
    }

    public List<DepositInvoice> depositInvoicesForCustomer(String customerId) {
        if (customerId == null || customerId.isBlank()) return List.of();
        return searchDepositInvoices(Map.of("location_ids", List.of(locationId), "customer_ids", List.of(customerId)));
    }

    private List<DepositInvoice> searchDepositInvoices(Map<String, Object> filter) {
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                .uri("/v2/invoices/search")
                .body(Map.of("query", Map.of("filter", filter, "sort", Map.of("field", "INVOICE_SORT_DATE", "order", "DESC")), "limit", 100))
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        List<DepositInvoice> out = new ArrayList<>();
        if (resp != null) for (com.fasterxml.jackson.databind.JsonNode n : resp.path("invoices")) out.add(DepositInvoice.from(n));
        return out;
    }

    /** The names of the lines on a Square order, to tell a deposit invoice from any other. */
    public List<String> orderLineNames(String orderId) {
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.get()
                .uri("/v2/orders/{id}", orderId)
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        List<String> names = new ArrayList<>();
        if (resp != null) for (com.fasterxml.jackson.databind.JsonNode li : resp.path("order").path("line_items")) names.add(li.path("name").asText(""));
        return names;
    }

    // ---- one promo discount per order (the pricing rule gives its amount once per line item) ----

    /** The full order as Square returns it (version, discounts with scope and catalog id, lines), for the promo applier. */
    public java.util.Optional<com.fasterxml.jackson.databind.JsonNode> orderRaw(String orderId) {
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.get()
                .uri("/v2/orders/{id}", orderId)
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        return resp == null || resp.path("order").isMissingNode() ? java.util.Optional.empty() : java.util.Optional.of(resp.path("order"));
    }

    /** Adds the catalog discount to the whole order once (scope ORDER): Square takes the fixed amount off the order total
     * and spreads it over the lines, whatever lines are added later. Fails with Square's version conflict when the order
     * changed meanwhile; the caller re-reads and retries. */
    public void addOrderDiscount(String orderId, int version, String catalogDiscountId, String idempotencyKey) {
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("location_id", locationId);
        order.put("version", version);
        order.put("discounts", List.of(Map.of("catalog_object_id", catalogDiscountId, "scope", "ORDER")));
        throttled(() -> http.put()
                .uri("/v2/orders/{id}", orderId)
                .body(Map.of("idempotency_key", idempotencyKey, "order", order))
                .retrieve()
                .toBodilessEntity());
    }

    /** What this token may do, from Square's token status (OAuth tokens only); empty when Square does not say. */
    public List<String> tokenScopes() {
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                .uri("/oauth2/token/status")
                .body(Map.of())
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        List<String> scopes = new ArrayList<>();
        if (resp != null) for (com.fasterxml.jackson.databind.JsonNode n : resp.path("scopes")) scopes.add(n.asText());
        return scopes;
    }

    /** Puts an email address on a customer that has none, so the invoice has somewhere to go. */
    public void setCustomerEmail(String customerId, String email) {
        throttled(() -> http.put()
                .uri("/v2/customers/{id}", customerId)
                .body(Map.of("email_address", email))
                .retrieve()
                .toBodilessEntity());
    }

    /** Every recent invoice for the whole location (no customer filter) — for surfacing paid
     * deposits that haven't been turned into a prepaid package yet. Same single-page, sorted-DESC,
     * capped-at-100 shape as {@link #invoicesForCustomer} — "recent", not a full historical scan. */
    public List<Invoice> recentInvoices() {
        Map<String, Object> body = Map.of(
                "query", Map.of(
                        "filter", Map.of("location_ids", List.of(locationId)),
                        "sort", Map.of("field", "INVOICE_SORT_DATE", "order", "DESC")),
                "limit", 100);
        InvoiceSearchResponse resp = throttled(() -> http.post()
                .uri("/v2/invoices/search")
                .body(body)
                .retrieve()
                .body(InvoiceSearchResponse.class));
        return resp == null || resp.invoices() == null ? List.of() : resp.invoices();
    }

    /** The free-text note staff keep on the Square customer profile, or null (also when the lookup fails). */
    public String customerNote(String id) {
        try {
            com.fasterxml.jackson.databind.JsonNode n = throttled(() ->
                    http.get().uri("/v2/customers/{id}", id).retrieve().body(com.fasterxml.jackson.databind.JsonNode.class));
            String note = n == null ? null : n.path("customer").path("note").asText(null);
            return note == null || note.isBlank() ? null : note.trim();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Read-modify-write of a customer's free-text note, guarded by the customer's version so a
     * concurrent staff edit makes Square reject the write (409) instead of being overwritten. Unlike
     * {@link #customerNote}, a failed read throws: a failed read must never turn into an overwrite. */
    public void updateCustomerNote(String customerId, java.util.function.UnaryOperator<String> change) {
        com.fasterxml.jackson.databind.JsonNode n = throttled(() ->
                http.get().uri("/v2/customers/{id}", customerId).retrieve().body(com.fasterxml.jackson.databind.JsonNode.class));
        com.fasterxml.jackson.databind.JsonNode c = n == null ? null : n.path("customer");
        if (c == null || c.path("id").isMissingNode()) {
            throw new IllegalStateException("Square customer not found");
        }
        String current = c.path("note").asText("");
        String updated = change.apply(current);
        if (updated.equals(current)) {
            return;
        }
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("note", updated);
        if (c.hasNonNull("version")) {
            body.put("version", c.path("version").asLong());
        }
        throttled(() -> http.put()
                .uri("/v2/customers/{customerId}", customerId)
                .body(body)
                .retrieve()
                .toBodilessEntity());
        customerCache.remove(customerId);
    }

    /** Read-modify-write of a booking's seller note (staff-only), guarded by the booking's version so a
     * concurrent edit makes Square reject the write (409). Needs the APPOINTMENTS_ALL_WRITE scope: a
     * missing scope surfaces as HttpClientErrorException (401/403) for the caller to report. Returns
     * false when the booking is gone or no longer upcoming/active. */
    public boolean updateBookingSellerNote(String bookingId, java.util.function.UnaryOperator<String> change) {
        com.fasterxml.jackson.databind.JsonNode n;
        try {
            n = throttled(() -> http.get().uri("/v2/bookings/{id}", bookingId).retrieve()
                    .body(com.fasterxml.jackson.databind.JsonNode.class));
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return false;
        }
        com.fasterxml.jackson.databind.JsonNode b = n == null ? null : n.path("booking");
        if (b == null || b.path("id").isMissingNode()) {
            return false;
        }
        String status = b.path("status").asText("");
        if (status.startsWith("CANCELLED") || "DECLINED".equals(status) || "NO_SHOW".equals(status)) {
            return false;
        }
        String current = b.path("seller_note").asText("");
        String updated = change.apply(current);
        if (updated.equals(current)) {
            return true;
        }
        Map<String, Object> booking = new java.util.HashMap<>();
        booking.put("seller_note", updated);
        if (b.hasNonNull("version")) {
            booking.put("version", b.path("version").asLong());
        }
        Map<String, Object> body = Map.of("booking", booking);
        throttled(() -> http.put().uri("/v2/bookings/{id}", bookingId).body(body).retrieve().toBodilessEntity());
        return true;
    }

    private java.util.Optional<Customer> fetchCustomer(String id) {
        try {
            CustomerResponse resp = throttled(() ->
                    http.get().uri("/v2/customers/{id}", id).retrieve().body(CustomerResponse.class));
            return java.util.Optional.ofNullable(resp == null ? null : resp.customer());
        } catch (RuntimeException ignored) {
            return java.util.Optional.empty(); // unresolvable
        }
    }

    /** Convert Square minor units (cents) to dollars; null money is treated as zero. */
    public static BigDecimal toDollars(Money money) {
        if (money == null || money.amount() == null) return BigDecimal.ZERO;
        return BigDecimal.valueOf(money.amount(), 2);
    }

    /** The inverse of {@link #toDollars} — dollars back to Square minor units (cents), USD. Used
     * to reconstruct a {@code Money} from a mirror row's already-converted {@code BigDecimal}
     * column (see {@code SquareMirrorMapper}, Phase 2) — never round-trips a distinction between
     * "was null" and "was zero" (both collapse to {@code toDollars}' own {@code ZERO}), which is
     * fine since every caller treats them identically anyway. Null in, null out. */
    public static Money toMoney(BigDecimal dollars) {
        if (dollars == null) return null;
        return new Money(dollars.movePointRight(2).longValueExact(), "USD");
    }

    /**
     * Whether an order was paid mostly in cash — its cash tenders outweigh its non-cash tenders. The
     * single source of truth for the cash/card split, shared by the month aggregator and the revenue
     * pulse so both attribute tender the same way.
     */
    public static boolean isCashOrder(Order o) {
        if (o == null || o.tenders() == null) return false;
        BigDecimal cash = BigDecimal.ZERO, other = BigDecimal.ZERO;
        for (Tender t : o.tenders()) {
            BigDecimal amt = toDollars(t.amountMoney());
            if ("CASH".equals(t.type())) cash = cash.add(amt);
            else other = other.add(amt);
        }
        return cash.compareTo(other) > 0;
    }

    /** A single order by id, uncached — used by the checkout-review automation's Square webhook
     * handler, which needs a fresh read at the moment of a real payment event rather than whatever
     * a TTL cache happened to have. Empty on any failure (never throws — the automation silently
     * skips rather than blocking on a transient Square error). */
    public java.util.Optional<Order> orderById(String orderId) {
        try {
            OrderResponse resp = throttled(() ->
                    http.get().uri("/v2/orders/{id}", orderId).retrieve().body(OrderResponse.class));
            return java.util.Optional.ofNullable(resp == null ? null : resp.order());
        } catch (RuntimeException e) {
            log.warn("Failed to fetch Square order {} for checkout-review automation: {}", orderId, e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /** Just the order's {@code source.name} — Square's own record of which product/channel
     * created the order ("Point of Sale" for a real in-salon checkout, "Invoices" for a Square
     * Invoice payment, etc.). Fetched via a second, narrow request rather than adding this to
     * {@link Order} itself — that record is constructed positionally by ~17 unrelated test
     * fixtures plus the month aggregator and prepaid-service logic, so appending a field there
     * would force touching all of them for what only {@link
     * com.salonreview.square.webhook.CheckoutReviewTriggerService} needs. Empty on any failure,
     * same "never block" contract as {@link #orderById}.
     *
     * <p>Added 2026-09-23 after two real customers (owner-confirmed: paid a deposit via a Square
     * Invoice, never actually visited) got a checkout_review_request "how was your visit" text
     * and were queued for a same-day-rebooking discount — see that class's own doc for the
     * 2026-08-17 history of a similar filter being removed for being unreliable at the time.
     * "Invoices" as the exact string is based on the owner's description of those two specific
     * orders' behavior, not a verified raw Square payload — if a future false positive/negative
     * shows up, check this method's actual returned value in the logs before assuming the string
     * is wrong. */
    public java.util.Optional<String> orderSourceName(String orderId) {
        try {
            OrderSourceResponse resp = throttled(() ->
                    http.get().uri("/v2/orders/{id}", orderId).retrieve().body(OrderSourceResponse.class));
            return java.util.Optional.ofNullable(resp)
                    .map(OrderSourceResponse::order)
                    .map(OrderSourceOnly::source)
                    .map(OrderSource::name);
        } catch (RuntimeException e) {
            log.warn("Failed to fetch Square order {} source: {}", orderId, e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /** The phone number on file for a Square customer, or {@code null} if absent/unresolvable — a
     * genuinely anonymous walk-in with no profile is the expected reason for {@code null}, not an
     * error (see design.md D2). */
    public String customerPhone(String customerId) {
        return fetchCustomer(customerId).map(Customer::phoneNumber)
                .filter(p -> p != null && !p.isBlank())
                .orElse(null);
    }

    /** The email address on file for a Square customer, or {@code null} if absent/unresolvable —
     * same "no error, just no value" contract as {@link #customerPhone}. Used by the win-back email
     * fallback (see {@code WinbackEmailFallbackScheduler}) to resolve who to send to; email consent
     * is implied by the customer having provided it at booking (see salonLandings'
     * {@code EMAIL_CONSENT_VERSION}), independent of SMS marketing consent. */
    public String customerEmail(String customerId) {
        return fetchCustomer(customerId).map(Customer::emailAddress)
                .filter(e -> e != null && !e.isBlank())
                .orElse(null);
    }

    public void updateCustomerName(String customerId, String givenName, String familyName) {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("given_name", givenName);
        body.put("family_name", familyName == null ? "" : familyName);
        throttled(() -> http.put()
                .uri("/v2/customers/{customerId}", customerId)
                .body(body)
                .retrieve()
                .toBodilessEntity());
        customerCache.remove(customerId);
    }

    /** Overwrites a Square customer's email address on file — used to fix an obviously-typo'd
     * domain found by an automated typo scan (owner request 2026-09-06, e.g. "gmail.con" ->
     * "gmail.com"). Uncached, mutating; throws on failure so the caller can report exactly which
     * customers failed to update rather than silently skipping them. Evicts the cached
     * {@link Customer} for this id so a subsequent {@link #customerEmail} reflects the change
     * immediately rather than the stale pre-update value. */
    public void updateCustomerEmail(String customerId, String newEmail) {
        Map<String, Object> body = Map.of("email_address", newEmail);
        throttled(() -> http.put()
                .uri("/v2/customers/{customerId}", customerId)
                .body(body)
                .retrieve()
                .toBodilessEntity());
        customerCache.remove(customerId);
    }

    /** The Square customer-group ids this customer belongs to — used by the
     * {@code same_day_rebooking_discount} automation to check Square's own "Text Subscribers"
     * segment as an alternate consent source (see openspec/changes/same-day-rebooking-discount
     * design.md D3). Empty (not null) if the customer can't be resolved or has no segments. */
    public List<String> customerSegmentIds(String customerId) {
        return fetchCustomer(customerId).map(Customer::segmentIds)
                .filter(java.util.Objects::nonNull)
                .orElse(List.of());
    }

    /** Batched sibling of the single-customer overload above — segment ids ride along on every
     * customer fetch, so this costs nothing beyond the same fetchCustomers() cache every other
     * batch accessor here already uses. Backs the Messages page's merged SMS-consent indicator
     * (Square's own segment as an alternate consent source alongside marketing.contacts — see
     * MarketingContactsService#resolveDisplayNames). Missing (not empty-list) for any customer id
     * that can't be resolved at all. */
    public Map<String, List<String>> customerSegmentIdsBatch(Collection<String> customerIds) {
        Map<String, List<String>> result = new HashMap<>();
        for (var e : fetchCustomers(customerIds).entrySet()) {
            List<String> segments = e.getValue().segmentIds();
            if (segments != null) result.put(e.getKey(), segments);
        }
        return result;
    }

    /** Fresh segment ids for many customers in Square's own batch endpoint (100 per request), not
     * one GET per customer. 2026-10-12: the Marketing Contacts list asked Square for each of ~275
     * contacts' consent segment one by one, ~14s per cold load. Not served from {@code
     * customerCache} on purpose: segment membership (SMS consent) can change, names can't.
     * Missing for any id Square can't resolve; a failed chunk just leaves its ids missing. */
    public Map<String, List<String>> customerSegmentIdsFresh(Collection<String> customerIds) {
        List<String> ids = customerIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        Map<String, List<String>> result = new HashMap<>();
        for (int i = 0; i < ids.size(); i += 100) {
            List<String> chunk = ids.subList(i, Math.min(i + 100, ids.size()));
            try {
                BulkRetrieveCustomersResponse resp = throttled(() -> http.post().uri("/v2/customers/bulk-retrieve")
                        .body(Map.of("customer_ids", chunk)).retrieve().body(BulkRetrieveCustomersResponse.class));
                if (resp == null || resp.responses() == null) continue;
                resp.responses().forEach((id, r) -> {
                    if (r != null && r.customer() != null) {
                        result.put(id, r.customer().segmentIds() == null ? List.of() : r.customer().segmentIds());
                    }
                });
            } catch (RuntimeException ignored) {
                // best-effort, same as every other read here
            }
        }
        return result;
    }

    public record BulkRetrieveCustomersResponse(Map<String, CustomerResponse> responses) {}

    /** Adds a customer to a Square customer group — used to enroll a customer in the same-day-
     * rebooking auto-discount group (see design.md D7). Uncached, mutating; throws on failure so
     * the caller (the internal enroll endpoint) can decide how to report it, rather than silently
     * swallowing it the way read-only lookups in this client do. */
    public void addCustomerToGroup(String customerId, String groupId) {
        throttled(() -> http.put()
                .uri("/v2/customers/{customerId}/groups/{groupId}", customerId, groupId)
                .retrieve()
                .toBodilessEntity());
    }

    /** Removes a customer from a Square customer group — used by the group-expiry sweep once a
     * customer's personal offer window passes (see design.md D7). Uncached, mutating; throws on
     * failure so the caller (the expiry scheduler) can leave the row unremoved and retry next
     * tick, matching this automation's fail-closed conventions elsewhere. */
    public void removeCustomerFromGroup(String customerId, String groupId) {
        throttled(() -> http.delete()
                .uri("/v2/customers/{customerId}/groups/{groupId}", customerId, groupId)
                .retrieve()
                .toBodilessEntity());
    }

    /** Creates a fresh, empty Square customer group — the one-time setup step for a new business's
     * self-service promo discount (see {@code com.salonreview.sms.PromoConfigService}). Uncached,
     * mutating; throws on failure so the caller can surface a real error to the owner rather than
     * silently proceeding with no group. */
    public String createCustomerGroup(String name) {
        Map<String, Object> body = Map.of(
                "idempotency_key", java.util.UUID.randomUUID().toString(),
                "group", Map.of("name", name));
        CreateCustomerGroupResponse resp = throttled(() -> http.post()
                .uri("/v2/customers/groups")
                .body(body)
                .retrieve()
                .body(CreateCustomerGroupResponse.class));
        if (resp == null || resp.group() == null || resp.group().id() == null) {
            throw new IllegalStateException("Square did not return a customer group id");
        }
        return resp.group().id();
    }

    /** Creates the one "matches every catalog item" product set a business's pricing rules share —
     * see {@code CatalogProductSet.all_products}. Called at most once per business (both the
     * same-day-rebooking and lapsed-winback pricing rules reuse the same set). */
    public String createAllProductsSet(String name) {
        Map<String, Object> object = Map.of(
                "type", "PRODUCT_SET",
                "id", "#productset",
                "present_at_all_locations", true,
                "product_set_data", Map.of("name", name, "all_products", true));
        return batchUpsertSingle(object, "#productset");
    }

    public record PromoCatalogIds(String discountCatalogId, String pricingRuleCatalogId) {}

    /** Creates a {@code FIXED_AMOUNT} discount plus the pricing rule that auto-applies it to any
     * order for a member of {@code customerGroupId} — see {@code CatalogDiscount}/
     * {@code CatalogPricingRule}. {@code minSpendCents} null means no minimum order subtotal. Both
     * objects are created in one batch so they're either both there or neither is. */
    public PromoCatalogIds createDiscountAndPricingRule(String name, long discountCents, String customerGroupId,
                                                          Long minSpendCents, String productSetCatalogId) {
        Map<String, Object> discountData = new LinkedHashMap<>();
        discountData.put("name", name);
        discountData.put("discount_type", "FIXED_AMOUNT");
        discountData.put("amount_money", Map.of("amount", discountCents, "currency", "USD"));

        Map<String, Object> discountObject = Map.of(
                "type", "DISCOUNT", "id", "#discount", "present_at_all_locations", true,
                "discount_data", discountData);

        Map<String, Object> pricingRuleData = new LinkedHashMap<>();
        pricingRuleData.put("name", name);
        pricingRuleData.put("discount_id", "#discount");
        pricingRuleData.put("match_products_id", productSetCatalogId);
        pricingRuleData.put("customer_group_ids_any", List.of(customerGroupId));
        if (minSpendCents != null) {
            pricingRuleData.put("minimum_order_subtotal_money", Map.of("amount", minSpendCents, "currency", "USD"));
        }
        Map<String, Object> pricingRuleObject = Map.of(
                "type", "PRICING_RULE", "id", "#pricingrule", "present_at_all_locations", true,
                "pricing_rule_data", pricingRuleData);

        Map<String, String> idMappings = batchUpsert(List.of(discountObject, pricingRuleObject));
        String discountId = idMappings.get("#discount");
        String pricingRuleId = idMappings.get("#pricingrule");
        if (discountId == null || pricingRuleId == null) {
            throw new IllegalStateException("Square did not return catalog ids for the new discount/pricing rule");
        }
        return new PromoCatalogIds(discountId, pricingRuleId);
    }

    /** Updates an existing discount amount and/or pricing rule minimum spend in place — Square
     * requires each object's current {@code version} to update it, so this fetches both first (a
     * stale version would otherwise 409). {@code minSpendCents} null clears the minimum entirely. */
    public void updatePromoTerms(String discountCatalogId, String pricingRuleCatalogId, long discountCents,
                                  Long minSpendCents) {
        CatalogBatchRetrieveResponse current = throttled(() -> http.post()
                .uri("/v2/catalog/batch-retrieve")
                .body(Map.of("object_ids", List.of(discountCatalogId, pricingRuleCatalogId)))
                .retrieve()
                .body(CatalogBatchRetrieveResponse.class));
        Map<String, Long> versions = new HashMap<>();
        CatalogPricingRuleData existingPricingRule = null;
        CatalogDiscountData existingDiscount = null;
        if (current != null && current.objects() != null) {
            for (CatalogObject obj : current.objects()) {
                versions.put(obj.id(), obj.version());
                if (obj.id().equals(pricingRuleCatalogId)) {
                    existingPricingRule = obj.pricingRuleData();
                }
                if (obj.id().equals(discountCatalogId)) {
                    existingDiscount = obj.discountData();
                }
            }
        }
        if (!versions.containsKey(discountCatalogId) || !versions.containsKey(pricingRuleCatalogId)) {
            throw new IllegalStateException("Could not look up current Square catalog object versions for update");
        }
        if (existingPricingRule == null) {
            throw new IllegalStateException("Could not look up the existing pricing rule's own data for update");
        }
        if (existingDiscount == null || existingDiscount.name() == null) {
            throw new IllegalStateException("Could not look up the existing discount's own data for update");
        }

        // Same "replace, not merge" trap as pricing_rule_data below — Square 400s on an update
        // that omits discount_data.name ("Attribute name required"), confirmed live.
        Map<String, Object> discountData = new LinkedHashMap<>();
        discountData.put("name", existingDiscount.name());
        discountData.put("discount_type", "FIXED_AMOUNT");
        discountData.put("amount_money", Map.of("amount", discountCents, "currency", "USD"));
        Map<String, Object> discountObject = new LinkedHashMap<>();
        discountObject.put("type", "DISCOUNT");
        discountObject.put("id", discountCatalogId);
        discountObject.put("version", versions.get(discountCatalogId));
        discountObject.put("present_at_all_locations", true);
        discountObject.put("discount_data", discountData);

        // Square's catalog upsert replaces pricing_rule_data wholesale, not a partial merge —
        // discount_id/match_products_id/customer_group_ids_any must be re-sent every time or
        // Square silently drops them (confirmed live: omitting discount_id alone 400s with
        // "'discount_id' or 'service_charge_id' should be set", but a *successful* omission of
        // match_products_id/customer_group_ids_any would be just as real a bug, just a quieter
        // one — the rule would stop matching anything).
        Map<String, Object> pricingRuleData = new LinkedHashMap<>();
        if (existingPricingRule.name() != null) {
            pricingRuleData.put("name", existingPricingRule.name());
        }
        pricingRuleData.put("discount_id", existingPricingRule.discountId());
        pricingRuleData.put("match_products_id", existingPricingRule.matchProductsId());
        pricingRuleData.put("customer_group_ids_any", existingPricingRule.customerGroupIdsAny());
        if (minSpendCents != null) {
            pricingRuleData.put("minimum_order_subtotal_money", Map.of("amount", minSpendCents, "currency", "USD"));
        }
        Map<String, Object> pricingRuleObject = new LinkedHashMap<>();
        pricingRuleObject.put("type", "PRICING_RULE");
        pricingRuleObject.put("id", pricingRuleCatalogId);
        pricingRuleObject.put("version", versions.get(pricingRuleCatalogId));
        pricingRuleObject.put("present_at_all_locations", true);
        pricingRuleObject.put("pricing_rule_data", pricingRuleData);

        batchUpsert(List.of(discountObject, pricingRuleObject));
    }

    /** Shared write path for {@link #createDiscountAndPricingRule} and {@link #updatePromoTerms} —
     * returns the client-supplied {@code #tempId} → real Square catalog id mapping for every
     * object in the batch (unmapped for objects passed with a real id, i.e. an update). */
    private Map<String, String> batchUpsert(List<Map<String, Object>> objects) {
        Map<String, Object> body = Map.of(
                "idempotency_key", java.util.UUID.randomUUID().toString(),
                "batches", List.of(Map.of("objects", objects)));
        CatalogBatchUpsertResponse resp = throttled(() -> http.post()
                .uri("/v2/catalog/batch-upsert")
                .body(body)
                .retrieve()
                .body(CatalogBatchUpsertResponse.class));
        Map<String, String> mapped = new HashMap<>();
        if (resp != null && resp.idMappings() != null) {
            for (CatalogIdMapping m : resp.idMappings()) {
                mapped.put(m.clientObjectId(), m.objectId());
            }
        }
        return mapped;
    }

    private String batchUpsertSingle(Map<String, Object> object, String tempId) {
        String id = batchUpsert(List.of(object)).get(tempId);
        if (id == null) {
            throw new IllegalStateException("Square did not return a catalog id for " + tempId);
        }
        return id;
    }

    // --- Response models (only the fields we use; unknown JSON ignored) ---

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Money(Long amount, String currency) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record TeamMember(String id, String givenName, String familyName, String status,
                             Boolean isOwner, String emailAddress, WageSetting wageSetting) {
        public String fullName() {
            return ((givenName == null ? "" : givenName) + " " + (familyName == null ? "" : familyName)).trim();
        }

        public boolean owner() {
            return Boolean.TRUE.equals(isOwner);
        }

        /** The team member's Square job title (from their first job assignment), or null. */
        public String jobTitle() {
            if (wageSetting == null || wageSetting.jobAssignments() == null
                    || wageSetting.jobAssignments().isEmpty()) {
                return null;
            }
            return wageSetting.jobAssignments().get(0).jobTitle();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CustomerResponse(Customer customer) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Customer(String id, String givenName, String familyName, String createdAt, String phoneNumber,
                           String emailAddress, List<String> segmentIds) {
        public String fullName() {
            return ((givenName == null ? "" : givenName) + " " + (familyName == null ? "" : familyName)).trim();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CustomersListResponse(List<Customer> customers, String cursor) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CustomersSearchResponse(List<Customer> customers, String cursor) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Invoice(String id, String invoiceNumber, String title, String status, String createdAt,
                          List<PaymentRequest> paymentRequests, PrimaryRecipient primaryRecipient) {
        /** The invoice total (sum of its payment requests' computed amounts), in dollars. */
        public BigDecimal total() {
            if (paymentRequests == null) return BigDecimal.ZERO;
            BigDecimal t = BigDecimal.ZERO;
            for (PaymentRequest pr : paymentRequests) t = t.add(toDollars(pr.computedAmountMoney()));
            return t;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record PrimaryRecipient(String customerId) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record PaymentRequest(Money computedAmountMoney) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record InvoiceSearchResponse(List<Invoice> invoices, String cursor) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record WageSetting(List<JobAssignment> jobAssignments) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record JobAssignment(String jobTitle, String jobId) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record TeamMemberSearchResponse(List<TeamMember> teamMembers) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record AppointmentSegment(String teamMemberId, String serviceVariationId, Integer durationMinutes) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Booking(String id, String status, String startAt, String createdAt, String updatedAt,
                          String locationId, String customerId, String sellerNote, String customerNote,
                          List<AppointmentSegment> appointmentSegments) {
        Booking withCustomerId(String newCustomerId) {
            return new Booking(id, status, startAt, createdAt, updatedAt, locationId, newCustomerId,
                    sellerNote, customerNote, appointmentSegments);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record BookingResponse(Booking booking) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record BookingsListResponse(List<Booking> bookings, String cursor) {}

    /** One order-level discount's own applied amount to THIS line item — links back to {@link
     * OrderDiscount#uid} via {@link #discountUid}. Square applies a discount at the order level but
     * prorates/records it per line item here, which is what lets {@link
     * com.salonreview.square.PrepaidService} tell "this line item's price was reduced by the salon's
     * own 'Deposit' discount" apart from an ordinary promo discount on the same line item. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record AppliedDiscount(String uid, String discountUid, Money appliedMoney) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record OrderLineItem(String uid, String name, String quantity, String catalogObjectId,
                                Money basePriceMoney, Money grossSalesMoney, Money totalMoney,
                                Money totalDiscountMoney, List<AppliedDiscount> appliedDiscounts) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Tender(String id, String type, Money amountMoney) {}

    /** One order-level discount definition — {@code name} is what {@link
     * com.salonreview.square.PrepaidService} matches against to recognize the salon's own "Deposit"
     * discount (applied at checkout when a client's prepaid balance covers part of a visit) apart
     * from an ordinary promo discount (e.g. a holiday sale). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record OrderDiscount(String uid, String name, Money appliedMoney) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Order(String id, String locationId, String customerId, String state, String closedAt,
                        String createdAt, List<OrderLineItem> lineItems, Money totalTipMoney,
                        Money totalDiscountMoney, List<Tender> tenders, List<Fulfillment> fulfillments,
                        List<OrderDiscount> discounts) {
        Order withCustomerId(String newCustomerId) {
            return new Order(id, locationId, newCustomerId, state, closedAt, createdAt, lineItems,
                    totalTipMoney, totalDiscountMoney, tenders, fulfillments, discounts);
        }
    }

    /** Present on any order linked to a Square Appointment — regardless of payment channel; not a
     * reliable online-vs-in-salon signal (see the 2026-08-17 note on {@link
     * com.salonreview.square.webhook.CheckoutReviewTriggerService#handlePaymentUpdated}). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Fulfillment(String type, String state) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record OrderResponse(Order order) {}

    /** Narrow types for {@link #orderSourceName} — deliberately separate from {@link Order}/
     * {@link OrderResponse}, see that method's own doc. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record OrderSource(String name) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record OrderSourceOnly(OrderSource source) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record OrderSourceResponse(OrderSourceOnly order) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Location(String id, String name, String timezone, String currency, String merchantId) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record LocationResponse(Location location) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record OrderSearchResponse(List<Order> orders, String cursor) {}

    /** A Square Payment — {@code orderId} is null when the charge was taken directly (e.g. "charge
     * card on file" from a customer profile) rather than through an Order/checkout, which is exactly
     * the case the order-based reconciliation pipeline can't see on its own. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Payment(String id, String orderId, String customerId, String status,
                          String createdAt, Money totalMoney, Money tipMoney) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record PaymentsListResponse(List<Payment> payments, String cursor) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CatalogItemVariationData(String name, String itemId, Money priceMoney) {}

    /** Parent catalog item — Square models a "service" as an item with one or more variations.
     * {@code variations} is only populated by {@code /v2/catalog/list} (each variation embedded
     * inline as its own {@link CatalogObject}) — {@link #catalogNames}/{@link #catalogPrices}'
     * batch-retrieve calls don't need it and leave it null. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CatalogItemData(String name, List<CatalogObject> variations) {}

    /** Only the fields {@link #updatePromoTerms} needs to preserve when it overwrites this
     * object's version — Square's catalog upsert replaces {@code pricing_rule_data} wholesale, so
     * every field not re-sent (not just the one actually changing) is silently wiped. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CatalogPricingRuleData(String name, String discountId, String matchProductsId,
                                         List<String> customerGroupIdsAny) {}

    /** Same "must re-send every field on update, not just the one changing" reasoning as
     * {@link CatalogPricingRuleData} — {@code name} specifically is Square-required and confirmed
     * live to 400 ("Attribute name required") when omitted on an update. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CatalogDiscountData(String name) {}

    /** {@code presentAtAllLocations}/{@code presentAtLocationIds}/{@code absentAtLocationIds} are
     * top-level fields on every catalog object (item AND its variations each carry their own copy)
     * controlling per-location visibility — see {@link #isPresentAtLocation}. Found live
     * 2026-08-25: a Square seller account can carry catalog items from other, unrelated (including
     * fully inactive) locations under the same merchant, and {@code /v2/catalog/list} returns them
     * all with no location filter of its own — an owner searching this business's own catalog
     * (see {@link #searchCatalogItemVariations}) saw items like "Full Lips"/"Eyebrows" that don't
     * exist anywhere in this business's own Square dashboard, because they belonged to two
     * inactive legacy locations on the same account. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CatalogObject(String type, String id, Long version,
                                CatalogItemVariationData itemVariationData,
                                CatalogItemData itemData,
                                CatalogPricingRuleData pricingRuleData,
                                CatalogDiscountData discountData,
                                Boolean presentAtAllLocations,
                                List<String> presentAtLocationIds,
                                List<String> absentAtLocationIds) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CatalogBatchRetrieveResponse(List<CatalogObject> objects,
                                               List<CatalogObject> relatedObjects) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CatalogListResponse(List<CatalogObject> objects, String cursor) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CatalogIdMapping(String clientObjectId, String objectId) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CatalogBatchUpsertResponse(List<CatalogIdMapping> idMappings) {}


    /** Customers matching an exact phone or email, straight from Square (uncached): lead intake must
     * see a customer another channel created seconds ago, so it can never create a duplicate. */
    public List<Customer> findCustomersExact(String phoneE164, String email) {
        List<Customer> out = new ArrayList<>();
        if (phoneE164 != null && !phoneE164.isBlank()) out.addAll(searchExact("phone_number", phoneE164));
        if (email != null && !email.isBlank()) {
            for (Customer c : searchExact("email_address", email.trim())) {
                if (out.stream().noneMatch(o -> o.id().equals(c.id()))) out.add(c);
            }
        }
        return out;
    }

    /** First customer matching an exact field (limit 1), as the public landing forms look people up. */
    public Customer firstCustomerExact(String field, String value) {
        Map<String, Object> body = Map.of("query", Map.of("filter", Map.of(field, Map.of("exact", value))), "limit", 1);
        CustomersSearchResponse resp = throttled(() -> http.post()
                .uri("/v2/customers/search")
                .body(body)
                .retrieve()
                .body(CustomersSearchResponse.class));
        return resp == null || resp.customers() == null || resp.customers().isEmpty() ? null : resp.customers().get(0);
    }

    /** Customer created by a public landing form: the phone goes in exactly as submitted, and the
     * profile carries the same reference_id the former landing service used. */
    public Customer createLandingCustomer(String givenName, String familyName, String rawPhone, String email,
                                          String referenceId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", java.util.UUID.randomUUID().toString());
        body.put("given_name", givenName);
        body.put("family_name", familyName);
        if (email != null) body.put("email_address", email);
        body.put("phone_number", rawPhone);
        body.put("reference_id", referenceId);
        CustomerResponse resp = throttled(() -> http.post()
                .uri("/v2/customers")
                .body(body)
                .retrieve()
                .body(CustomerResponse.class));
        if (resp == null || resp.customer() == null || resp.customer().id() == null) {
            throw new IllegalStateException("Square did not return a customer");
        }
        return resp.customer();
    }

    /** Raw location record (address included), cached; for the street address in consultation texts. */
    public com.fasterxml.jackson.databind.JsonNode landingLocation() {
        return cached("landing:location", Duration.ofHours(1), () -> {
            com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.get()
                    .uri("/v2/locations/{id}", locationId)
                    .retrieve()
                    .body(com.fasterxml.jackson.databind.JsonNode.class));
            return resp == null ? com.fasterxml.jackson.databind.node.MissingNode.getInstance() : resp.path("location");
        });
    }

    public record LandingSegment(String variationId, long variationVersion, int durationMinutes) {
    }

    /** Raw business booking profile (cancellation policy text), cached. */
    public com.fasterxml.jackson.databind.JsonNode landingBookingProfile() {
        return cached("landing:booking-profile", Duration.ofHours(1), () -> {
            com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.get()
                    .uri("/v2/bookings/business-booking-profile")
                    .retrieve()
                    .body(com.fasterxml.jackson.databind.JsonNode.class));
            return resp == null ? com.fasterxml.jackson.databind.node.MissingNode.getInstance()
                    : resp.path("business_booking_profile");
        });
    }

    /** Creates a single-segment appointment and returns Square's raw booking. Square errors surface
     * as RestClientResponseException so the caller can read the error codes. */
    public com.fasterxml.jackson.databind.JsonNode landingCreateBooking(String customerId, String startAt,
            String teamMemberId, String variationId, long variationVersion, int durationMinutes,
            String customerNote, String sellerNote) {
        return landingCreateBooking(customerId, startAt, teamMemberId,
                List.of(new LandingSegment(variationId, variationVersion, durationMinutes)), customerNote, sellerNote);
    }

    /** Creates an appointment with one or more back-to-back segments, all with the same team member. */
    public com.fasterxml.jackson.databind.JsonNode landingCreateBooking(String customerId, String startAt,
            String teamMemberId, List<LandingSegment> segments, String customerNote, String sellerNote) {
        List<Map<String, Object>> segs = new ArrayList<>();
        for (LandingSegment s : segments) {
            Map<String, Object> segment = new LinkedHashMap<>();
            segment.put("duration_minutes", s.durationMinutes());
            segment.put("service_variation_id", s.variationId());
            segment.put("service_variation_version", s.variationVersion());
            segment.put("team_member_id", teamMemberId);
            segs.add(segment);
        }
        Map<String, Object> booking = new LinkedHashMap<>();
        booking.put("start_at", startAt);
        booking.put("location_id", locationId);
        booking.put("customer_id", customerId);
        booking.put("customer_note", customerNote);
        if (sellerNote != null && !sellerNote.isEmpty()) booking.put("seller_note", sellerNote);
        booking.put("appointment_segments", segs);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", java.util.UUID.randomUUID().toString());
        body.put("booking", booking);
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                .uri("/v2/bookings")
                .body(body)
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        if (resp == null || !resp.path("booking").isObject()) {
            throw new IllegalStateException("Square did not return a booking");
        }
        return resp.path("booking");
    }

    /** Cancels a booking; used to roll back a reservation and to clean up verification data. */
    public void landingCancelBooking(String bookingId) {
        throttled(() -> http.post()
                .uri("/v2/bookings/{id}/cancel", bookingId)
                .body(Map.of())
                .retrieve()
                .toBodilessEntity());
    }

    /** Charges a card nonce at this client's location (autocomplete). A reused idempotency key returns
     * the original payment, so a retry after a lost response cannot double-charge. Square errors
     * surface as RestClientResponseException so the caller can read the error codes. */
    public com.fasterxml.jackson.databind.JsonNode landingCreatePayment(String idempotencyKey, String sourceId,
            long amountCents, String customerId, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source_id", sourceId);
        body.put("idempotency_key", idempotencyKey);
        body.put("amount_money", Map.of("amount", amountCents, "currency", "USD"));
        body.put("location_id", locationId);
        body.put("customer_id", customerId);
        body.put("note", note);
        body.put("autocomplete", true);
        com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.post()
                .uri("/v2/payments")
                .body(body)
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
        if (resp == null || !resp.path("payment").isObject()) {
            throw new IllegalStateException("Square did not return a payment");
        }
        return resp.path("payment");
    }

    /** Raw refunds created at or after {@code begin}, all pages. Read-only. */
    public List<com.fasterxml.jackson.databind.JsonNode> refundsSince(Instant begin) {
        List<com.fasterxml.jackson.databind.JsonNode> all = new ArrayList<>();
        String cursor = null;
        do {
            final String c = cursor;
            com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.get()
                    .uri(b -> {
                        b.path("/v2/refunds").queryParam("limit", 100).queryParam("begin_time", begin.toString());
                        if (c != null) b.queryParam("cursor", c);
                        return b.build();
                    })
                    .retrieve()
                    .body(com.fasterxml.jackson.databind.JsonNode.class));
            if (resp != null && resp.path("refunds").isArray()) resp.path("refunds").forEach(all::add);
            cursor = resp == null ? null : resp.path("cursor").asText(null);
        } while (cursor != null && !cursor.isBlank());
        return all;
    }

    /** One payment as Square returns it, or empty when it cannot be read. Read-only. */
    public java.util.Optional<com.fasterxml.jackson.databind.JsonNode> paymentRaw(String paymentId) {
        try {
            com.fasterxml.jackson.databind.JsonNode resp = throttled(() -> http.get()
                    .uri("/v2/payments/{id}", paymentId)
                    .retrieve()
                    .body(com.fasterxml.jackson.databind.JsonNode.class));
            return resp == null || !resp.path("payment").isObject() ? java.util.Optional.empty() : java.util.Optional.of(resp.path("payment"));
        } catch (RuntimeException e) {
            return java.util.Optional.empty();
        }
    }

    /** Refunds a payment in full; used only to clean up verification charges. */
    public com.fasterxml.jackson.databind.JsonNode landingRefundPayment(String paymentId, long amountCents) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", java.util.UUID.randomUUID().toString());
        body.put("payment_id", paymentId);
        body.put("amount_money", Map.of("amount", amountCents, "currency", "USD"));
        return throttled(() -> http.post()
                .uri("/v2/refunds")
                .body(body)
                .retrieve()
                .body(com.fasterxml.jackson.databind.JsonNode.class));
    }

    private List<Customer> searchExact(String field, String value) {
        Map<String, Object> body = Map.of("query", Map.of("filter", Map.of(field, Map.of("exact", value))));
        CustomersSearchResponse resp = throttled(() -> http.post()
                .uri("/v2/customers/search")
                .body(body)
                .retrieve()
                .body(CustomersSearchResponse.class));
        return resp == null || resp.customers() == null ? List.of() : resp.customers();
    }

    /** Creates a customer; idempotent per key so a retried webhook cannot make two profiles. */
    public Customer createCustomer(String idempotencyKey, String givenName, String familyName, String phoneE164,
                                   String email, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", idempotencyKey);
        if (givenName != null && !givenName.isBlank()) body.put("given_name", givenName);
        if (familyName != null && !familyName.isBlank()) body.put("family_name", familyName);
        if (phoneE164 != null && !phoneE164.isBlank()) body.put("phone_number", phoneE164);
        if (email != null && !email.isBlank()) body.put("email_address", email.trim());
        if (note != null && !note.isBlank()) body.put("note", note);
        CustomerResponse resp = throttled(() -> http.post()
                .uri("/v2/customers")
                .body(body)
                .retrieve()
                .body(CustomerResponse.class));
        if (resp == null || resp.customer() == null || resp.customer().id() == null) {
            throw new IllegalStateException("Square did not return a customer");
        }
        return resp.customer();
    }

    /** Id of the customer group with this exact name, creating it when missing. */
    public String ensureCustomerGroup(String name) {
        String cursor = null;
        do {
            final String c = cursor;
            CustomerGroupsListResponse resp = throttled(() -> http.get()
                    .uri(b -> {
                        b.path("/v2/customers/groups");
                        if (c != null) b.queryParam("cursor", c);
                        return b.build();
                    })
                    .retrieve()
                    .body(CustomerGroupsListResponse.class));
            if (resp != null && resp.groups() != null) {
                for (SquareCustomerGroup g : resp.groups()) if (name.equals(g.name())) return g.id();
            }
            cursor = resp == null ? null : resp.cursor();
        } while (cursor != null && !cursor.isBlank());
        return createCustomerGroup(name);
    }

    /** Creates the string custom attribute on customers if it does not exist yet (visible and editable in the Dashboard). */
    public void ensureCustomerStringAttribute(String key, String label, String description) {
        CustomAttrDefsResponse resp = throttled(() -> http.get()
                .uri("/v2/customers/custom-attribute-definitions")
                .retrieve()
                .body(CustomAttrDefsResponse.class));
        if (resp != null && resp.customAttributeDefinitions() != null
                && resp.customAttributeDefinitions().stream().anyMatch(d -> d.key() != null && (key.equals(d.key()) || d.key().endsWith(":" + key)))) return;
        Map<String, Object> body = Map.of(
                "idempotency_key", "attr-" + key,
                "custom_attribute_definition", Map.of(
                        "key", key, "name", label, "description", description,
                        "visibility", "VISIBILITY_READ_WRITE_VALUES",
                        "schema", Map.of("$ref", "https://developer-production-s.squarecdn.com/schemas/v1/common.json#squareup.common.String")));
        throttled(() -> http.post()
                .uri("/v2/customers/custom-attribute-definitions")
                .header("Square-Version", "2025-10-16")
                .body(body)
                .retrieve()
                .toBodilessEntity());
    }

    /** Current string value of a customer's custom attribute, or null. */
    public String customerAttribute(String customerId, String key) {
        try {
            CustomAttrResponse resp = throttled(() -> http.get()
                    .uri("/v2/customers/{id}/custom-attributes/{key}", customerId, key)
                    .header("Square-Version", "2025-10-16")
                    .retrieve()
                    .body(CustomAttrResponse.class));
            return resp == null || resp.customAttribute() == null || resp.customAttribute().value() == null
                    ? null : resp.customAttribute().value().asText();
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            return null;
        }
    }

    public void setCustomerAttribute(String customerId, String key, String value) {
        Map<String, Object> body = Map.of("custom_attribute", Map.of("value", value));
        throttled(() -> http.post()
                .uri("/v2/customers/{id}/custom-attributes/{key}", customerId, key)
                .header("Square-Version", "2025-10-16")
                .body(body)
                .retrieve()
                .toBodilessEntity());
    }

    /** Raw keys of customer attribute definitions as the pinned API version sees them (diagnostics). */
    public List<String> customerAttributeKeys() {
        CustomAttrDefsResponse resp = throttled(() -> http.get()
                .uri("/v2/customers/custom-attribute-definitions")
                .header("Square-Version", "2025-10-16")
                .retrieve()
                .body(CustomAttrDefsResponse.class));
        return resp == null || resp.customAttributeDefinitions() == null ? List.of()
                : resp.customAttributeDefinitions().stream().map(CustomAttrDef::key).toList();
    }

    /** Deletes a customer; used to clean up verification data. */
    public void deleteCustomer(String customerId) {
        throttled(() -> http.delete().uri("/v2/customers/{id}", customerId).retrieve().toBodilessEntity());
        customerCache.remove(customerId);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record SquareCustomerGroup(String id, String name) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CreateCustomerGroupResponse(SquareCustomerGroup group) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CustomerGroupsListResponse(List<SquareCustomerGroup> groups, String cursor) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CustomAttrDef(String key) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CustomAttrDefsResponse(List<CustomAttrDef> customAttributeDefinitions) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CustomAttr(com.fasterxml.jackson.databind.JsonNode value) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record CustomAttrResponse(CustomAttr customAttribute) {}
}
