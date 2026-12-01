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
 * Minimal SignNow REST client: OAuth2 token grants, the current user, the template list and the
 * document calls of the enrollment agreement (upload, fields, template, copy, signing link, status,
 * download, delete, event subscriptions).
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

    /** {@code binary} replaces {@code body} for file uploads. */
    record Request(String method, String url, Map<String, String> headers, String body, byte[] binary) {
        Request(String method, String url, Map<String, String> headers, String body) {
            this(method, url, headers, body, null);
        }

        @Override
        public String toString() {
            return method + " " + url;
        }
    }

    /** {@code binary} is filled by the real transport, for downloads. */
    record Response(int status, String body, byte[] binary) {
        Response(int status, String body) {
            this(status, body, body == null ? null : body.getBytes(StandardCharsets.UTF_8));
        }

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
            HttpRequest.BodyPublisher publisher = request.binary() != null
                    ? HttpRequest.BodyPublishers.ofByteArray(request.binary())
                    : request.body() == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(request.body(), StandardCharsets.UTF_8);
            // Uploads and downloads of a PDF get more time than a plain call.
            boolean file = request.binary() != null || request.url().contains("/download");
            HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(request.url()))
                    .timeout(file ? TIMEOUT.multipliedBy(3) : TIMEOUT).method(request.method(), publisher);
            request.headers().forEach(builder::header);
            HttpResponse<byte[]> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Response(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8),
                    response.body());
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

    /** Uploads a PDF ({@code POST /document}) and returns the document id. */
    public String uploadDocument(SignNowEnvironment env, String accessToken, String fileName, byte[] pdf) {
        String boundary = "----salonreview" + java.util.UUID.randomUUID().toString().replace("-", "");
        byte[] head = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + fileName.replaceAll("[\"\\r\\n]", "") + "\"\r\nContent-Type: application/pdf\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[head.length + pdf.length + tail.length];
        System.arraycopy(head, 0, body, 0, head.length);
        System.arraycopy(pdf, 0, body, head.length, pdf.length);
        System.arraycopy(tail, 0, body, head.length + pdf.length, tail.length);
        return requireId(call(new Request("POST", env.baseUrl() + "/document",
                Map.of("Authorization", "Bearer " + accessToken, "Accept", "application/json",
                        "Content-Type", "multipart/form-data; boundary=" + boundary), null, body),
                List.of(accessToken)));
    }

    /** {@code PUT /document/{id}}: the given fields replace the document's fields. */
    public void putFields(SignNowEnvironment env, String accessToken, String documentId,
                          List<Map<String, Object>> fields) {
        send(env, "PUT", "/document/" + encode(documentId), accessToken, Map.of("fields", fields));
    }

    public String createTemplate(SignNowEnvironment env, String accessToken, String documentId, String name) {
        return requireId(send(env, "POST", "/template", accessToken,
                Map.of("document_id", documentId, "document_name", name)));
    }

    /** A new document from a template; returns its id. */
    public String copyTemplate(SignNowEnvironment env, String accessToken, String templateId, String name) {
        return requireId(send(env, "POST", "/template/" + encode(templateId) + "/copy", accessToken,
                Map.of("document_name", name)));
    }

    public JsonNode document(SignNowEnvironment env, String accessToken, String documentId) {
        return get(env, "/document/" + encode(documentId), accessToken);
    }

    /** The audit trail: a JSON array of events. */
    public JsonNode history(SignNowEnvironment env, String accessToken, String documentId) {
        return get(env, "/document/" + encode(documentId) + "/historyfull", accessToken);
    }

    /** A signing link that needs no email invite; the signer needs no SignNow account. */
    public String signingLink(SignNowEnvironment env, String accessToken, String documentId,
                              String firstName, String lastName) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("document_id", documentId);
        if (firstName != null && !firstName.isBlank()) body.put("firstname", firstName);
        if (lastName != null && !lastName.isBlank()) body.put("lastname", lastName);
        JsonNode response = send(env, "POST", "/link", accessToken, body);
        String link = text(response, "url_no_signup");
        if (link == null) {
            throw new SignNowException(200, "SignNow returned no signing link");
        }
        return link;
    }

    /** The filled PDF with the document history pages (the signature certificate) appended. */
    public byte[] downloadSigned(SignNowEnvironment env, String accessToken, String documentId) {
        Response response = exchange(new Request("GET", env.baseUrl() + "/document/" + encode(documentId)
                + "/download?type=collapsed&with_history=1",
                Map.of("Authorization", "Bearer " + accessToken), null));
        if (response.status() < 200 || response.status() >= 300) {
            throw failure(response.status(), parse(response.body()), List.of(accessToken));
        }
        byte[] pdf = response.binary();
        if (pdf == null || pdf.length < 5 || !new String(pdf, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")) {
            throw new SignNowException(response.status(), "SignNow did not return a PDF");
        }
        return pdf;
    }

    /** Deletes a document or template. Already gone counts as done. */
    public void delete(SignNowEnvironment env, String accessToken, String documentId) {
        try {
            send(env, "DELETE", "/document/" + encode(documentId), accessToken, null);
        } catch (SignNowException e) {
            if (e.status() != 404) throw e;
        }
    }

    /** Webhooks 2.0 subscription for one document; returns the subscription id. */
    public String subscribe(SignNowEnvironment env, String accessToken, String documentId, String event,
                            String callback, String secretKey) {
        JsonNode response = send(env, "POST", "/v2/event-subscriptions", accessToken,
                Map.of("event", event, "entity_id", documentId,
                        "attributes", Map.of("callback", callback, "secret_key", secretKey,
                                "retry_count", 3, "use_tls_12", true)),
                List.of(secretKey));
        return text(response.path("data"), "id");
    }

    public void unsubscribe(SignNowEnvironment env, String accessToken, String subscriptionId) {
        send(env, "DELETE", "/v2/event-subscriptions/" + encode(subscriptionId), accessToken, null);
    }

    private JsonNode send(SignNowEnvironment env, String method, String path, String accessToken, Object body) {
        return send(env, method, path, accessToken, body, List.of());
    }

    /** A JSON call; an empty success body (204) comes back as an empty object. */
    private JsonNode send(SignNowEnvironment env, String method, String path, String accessToken, Object body,
                          List<String> extraSecrets) {
        String payload = null;
        if (body != null) {
            try {
                payload = json.writeValueAsString(body);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("Unserializable SignNow request", e);
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + accessToken);
        headers.put("Accept", "application/json");
        if (payload != null) headers.put("Content-Type", "application/json");
        Response response = exchange(new Request(method, env.baseUrl() + path, headers, payload));
        JsonNode parsed = parse(response.body());
        if (response.status() < 200 || response.status() >= 300) {
            List<String> secrets = new ArrayList<>(extraSecrets);
            secrets.add(accessToken);
            throw failure(response.status(), parsed, secrets);
        }
        return parsed == null ? json.createObjectNode() : parsed;
    }

    private static String requireId(JsonNode response) {
        String id = text(response, "id");
        if (id == null) {
            throw new SignNowException(200, "SignNow returned no id");
        }
        return id;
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

    private Response exchange(Request request) {
        try {
            return transport.send(request);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SignNowException(0, "The SignNow request was interrupted");
        } catch (Exception e) {
            throw new SignNowException(0, "Could not reach SignNow (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static SignNowException failure(int status, JsonNode body, List<String> secrets) {
        String detail = errorDetail(body);
        for (String secret : secrets) {
            if (detail != null && secret != null && !secret.isEmpty()) detail = detail.replace(secret, "[hidden]");
        }
        if (detail != null && detail.length() > 200) detail = detail.substring(0, 200);
        return new SignNowException(status, "SignNow HTTP " + status + (detail == null ? "" : ": " + detail));
    }

    private JsonNode call(Request request, List<String> secrets) {
        Response response = exchange(request);
        JsonNode body = parse(response.body());
        if (response.status() < 200 || response.status() >= 300) {
            throw failure(response.status(), body, secrets);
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
