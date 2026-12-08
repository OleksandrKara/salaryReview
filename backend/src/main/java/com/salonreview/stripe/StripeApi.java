package com.salonreview.stripe;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

/** The Stripe REST API over plain HTTP, only what the app needs. The key is sent as a bearer token and never logged. */
@Component
public class StripeApi {

    public record Response(int status, String body) {
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final String baseUrl;

    public StripeApi(@Value("${stripe.api-base-url:https://api.stripe.com}") String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    public Response get(String key, String path) {
        return send(request(key, path).GET());
    }

    /** A change in Stripe. A live key may only change things after {@link #setLiveWrites} turned them on for it. */
    public Response post(String key, String path, Map<String, String> form, String idempotencyKey) {
        requireWritable(key);
        String body = form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpRequest.Builder request = request(key, path).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey);
        return send(request);
    }

    public Response delete(String key, String path) {
        requireWritable(key);
        return send(request(key, path).DELETE());
    }

    // Live keys (by hash, never the key itself) that may change Stripe data right now: the owner's "Live invoices" switch.
    private final java.util.Set<Integer> liveWriteKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Called before every write with the state of the owner's switch; a live key is refused while it is off. */
    public void setLiveWrites(String key, boolean enabled) {
        if (enabled) liveWriteKeys.add(key.hashCode()); else liveWriteKeys.remove(key.hashCode());
    }

    /**
     * The one gate for everything that changes Stripe data: a test key always may, a live key only while the owner's
     * "Live invoices" switch is on for it.
     */
    private void requireWritable(String key) {
        StripeConnectionService.Mode mode = StripeConnectionService.modeOf(key).orElse(null);
        if (mode == null || (mode == StripeConnectionService.Mode.LIVE && !liveWriteKeys.contains(key.hashCode()))) {
            throw new LiveWriteRefusedException();
        }
    }

    public static class LiveWriteRefusedException extends RuntimeException {
        LiveWriteRefusedException() {
            super("Live invoices are switched off. Turn them on in Stripe settings, or use test mode.");
        }
    }

    private HttpRequest.Builder request(String key, String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + key).header("Stripe-Version", "2024-06-20");
    }

    private Response send(HttpRequest.Builder builder) {
        try {
            HttpRequest request = builder.build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        } catch (IOException e) {
            return new Response(0, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Response(0, "");
        }
    }
}
