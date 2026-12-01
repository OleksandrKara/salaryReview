package com.salonreview.signnow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Minimal SignNow REST client: OAuth2 token grants, the current user and the template list.
 * Stateless and credential-free: every call gets what it needs as arguments. Nothing here logs,
 * and every type that holds a secret hides it from {@code toString()}.
 */
@Component
public class SignNowClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    static final int FOLDER_PAGE = 100;
    private static final int GROUP_PAGE = 50;
    private static final int MAX_PAGES = 20;
    private static final int MAX_FOLDERS = 50;
    private static final Duration LISTING_BUDGET = Duration.ofSeconds(20);

    /** One HTTP call; replaceable in tests. */
    interface Transport {
        Response send(Request request) throws Exception;
    }

    record Request(String method, String url, Map<String, String> headers, String body) {
        @Override
        public String toString() {
            return method + " " + url;
        }
    }

    record Response(int status, String body) {
        @Override
        public String toString() {
            return "HTTP " + status;
        }
    }

    public record Tokens(String accessToken, String refreshToken) {
        @Override
        public String toString() {
            return "Tokens[hidden]";
        }
    }

    public record Template(String id, String name, boolean group) {
    }

    private final Transport transport;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public SignNowClient() {
        this(httpTransport());
    }

    SignNowClient(Transport transport) {
        this.transport = transport;
    }

    private static Transport httpTransport() {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        return request -> {
            HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(request.url())).timeout(TIMEOUT)
                    .method(request.method(), request.body() == null
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(request.body(), StandardCharsets.UTF_8));
            request.headers().forEach(builder::header);
            HttpResponse<String> response = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(response.statusCode(), response.body());
        };
    }

    /** OAuth2 password grant. The email and password are used for this one call only. */
    public Tokens passwordGrant(SignNowEnvironment env, String clientId, String clientSecret,
                                String email, String password) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "password");
        form.put("username", email);
        form.put("password", password);
        form.put("scope", "*");
        Tokens tokens = token(env, clientId, clientSecret, form, List.of(clientSecret, password, email));
        if (tokens.refreshToken() == null) {
            throw new SignNowException(200, "SignNow returned no refresh token");
        }
        return tokens;
    }

    /** New access token from a refresh token. SignNow may rotate the refresh token: the caller must
     * store {@link Tokens#refreshToken()} when it is not null. */
    public Tokens refresh(SignNowEnvironment env, String clientId, String clientSecret, String refreshToken) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", refreshToken);
        return token(env, clientId, clientSecret, form, List.of(clientSecret, refreshToken));
    }

    /** The connected account's email as SignNow reports it ({@code GET /user}). */
    public String userEmail(SignNowEnvironment env, String accessToken) {
        JsonNode user = get(env, "/user", accessToken);
        String email = text(user, "primary_email");
        if (email == null) {
            JsonNode first = user.path("emails").path(0);
            email = first.isTextual() ? first.asText() : text(first, "email");
        }
        return email;
    }

    /** Document templates from the root folder and its top-level folders (trash excluded), plus
     * template groups. Folders are read in parallel and the whole listing has a time budget, so a
     * large account cannot make the settings page wait: whatever arrived in time is returned. */
    public List<Template> templates(SignNowEnvironment env, String accessToken) {
        JsonNode root = get(env, "/user/folder", accessToken);
        List<String> folderIds = new ArrayList<>();
        if (text(root, "id") != null) folderIds.add(text(root, "id"));
        for (JsonNode folder : root.path("folders")) {
            String name = text(folder, "name");
            if (text(folder, "id") != null && (name == null || !name.toLowerCase().startsWith("trash"))) {
                folderIds.add(text(folder, "id"));
            }
        }
        Map<String, Template> found = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<?>> tasks = new ArrayList<>();
            for (String folderId : folderIds.subList(0, Math.min(folderIds.size(), MAX_FOLDERS))) {
                tasks.add(pool.submit(() -> folderTemplates(env, accessToken, folderId, found)));
            }
            tasks.add(pool.submit(() -> templateGroups(env, accessToken, found)));
            long deadline = System.nanoTime() + LISTING_BUDGET.toNanos();
            for (java.util.concurrent.Future<?> task : tasks) {
                long left = deadline - System.nanoTime();
                if (left <= 0) break;
                try {
                    task.get(left, java.util.concurrent.TimeUnit.NANOSECONDS);
                } catch (java.util.concurrent.TimeoutException e) {
                    break;
                } catch (java.util.concurrent.ExecutionException e) {
                    // one folder that fails must not hide the others
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return found.values().stream().sorted(java.util.Comparator.comparing(Template::name,
                String.CASE_INSENSITIVE_ORDER)).toList();
    }

    private void folderTemplates(SignNowEnvironment env, String accessToken, String folderId,
                                 Map<String, Template> found) {
        for (int page = 0; page < MAX_PAGES; page++) {
            JsonNode body;
            try {
                body = get(env, "/folder/" + encode(folderId) + "?entity_type=template&limit=" + FOLDER_PAGE
                        + "&offset=" + page * FOLDER_PAGE, accessToken);
            } catch (SignNowException e) {
                // A shared folder this user may not open must not fail the whole check.
                if (e.status() == 403 || e.status() == 404) return;
                throw e;
            }
            JsonNode documents = body.path("documents");
            for (JsonNode doc : documents) {
                String type = text(doc, "type") != null ? text(doc, "type") : text(doc, "entity_type");
                String id = text(doc, "id");
                if (id != null && ("template".equals(type) || doc.path("template").asBoolean(false))) {
                    String name = text(doc, "document_name");
                    found.putIfAbsent(id, new Template(id, name == null ? "(untitled)" : name, false));
                }
            }
            if (documents.size() < FOLDER_PAGE) return;
        }
    }

    private void templateGroups(SignNowEnvironment env, String accessToken, Map<String, Template> found) {
        for (int page = 0; page < MAX_PAGES; page++) {
            JsonNode body;
            try {
                body = get(env, "/user/documentgroup/templates?limit=" + GROUP_PAGE + "&offset=" + page * GROUP_PAGE,
                        accessToken);
            } catch (SignNowException e) {
                // Template groups are not available on every plan.
                return; // not available on every plan, and never worth failing the whole check
            }
            JsonNode groups = body.path("document_group_templates");
            for (JsonNode group : groups) {
                String id = text(group, "template_group_id");
                if (id != null) {
                    String name = text(group, "template_group_name");
                    found.putIfAbsent(id, new Template(id, name == null ? "(untitled)" : name, true));
                }
            }
            if (groups.size() < GROUP_PAGE) return;
        }
    }

    private Tokens token(SignNowEnvironment env, String clientId, String clientSecret, Map<String, String> form,
                         List<String> secrets) {
        String basic = Base64.getEncoder()
                .encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        String body = form.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                .collect(Collectors.joining("&"));
        JsonNode response = call(new Request("POST", env.baseUrl() + "/oauth2/token",
                Map.of("Authorization", "Basic " + basic,
                        "Content-Type", "application/x-www-form-urlencoded",
                        "Accept", "application/json"),
                body), secrets);
        String access = text(response, "access_token");
        if (access == null) {
            throw new SignNowException(200, "SignNow returned no access token");
        }
        return new Tokens(access, text(response, "refresh_token"));
    }

    private JsonNode get(SignNowEnvironment env, String path, String accessToken) {
        return call(new Request("GET", env.baseUrl() + path,
                Map.of("Authorization", "Bearer " + accessToken, "Accept", "application/json"), null),
                List.of(accessToken));
    }

    private JsonNode call(Request request, List<String> secrets) {
        Response response;
        try {
            response = transport.send(request);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SignNowException(0, "The SignNow request was interrupted");
        } catch (Exception e) {
            throw new SignNowException(0, "Could not reach SignNow (" + e.getClass().getSimpleName() + ")");
        }
        JsonNode body = parse(response.body());
        if (response.status() < 200 || response.status() >= 300) {
            String detail = errorDetail(body);
            for (String secret : secrets) {
                if (detail != null && secret != null && !secret.isEmpty()) detail = detail.replace(secret, "[hidden]");
            }
            if (detail != null && detail.length() > 200) detail = detail.substring(0, 200);
            throw new SignNowException(response.status(),
                    "SignNow HTTP " + response.status() + (detail == null ? "" : ": " + detail));
        }
        if (body == null) {
            throw new SignNowException(response.status(), "SignNow returned an unreadable response");
        }
        return body;
    }

    private JsonNode parse(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            return json.readTree(body);
        } catch (Exception e) {
            return null;
        }
    }

    /** Only SignNow's own error fields, never the raw body. */
    private static String errorDetail(JsonNode body) {
        if (body == null) return null;
        // OAuth errors carry a code ("invalid_client") and sometimes a description: keep both.
        String code = text(body, "error");
        String description = text(body, "error_description");
        if (code != null) return description == null ? code : code + ": " + description;
        if (description != null) return description;
        String message = text(body, "message");
        return message != null ? message : text(body.path("errors").path(0), "message");
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isValueNode() && !value.isNull() && !value.asText().isBlank()
                ? value.asText() : null;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
