package com.salonreview.email;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gmail API through a service account with domain-wide delegation: an RS256 JWT with {@code sub} = the mailbox is
 * exchanged for an access token (same hand-rolled approach as {@code GoogleServiceAccountAuth}). Nothing here logs
 * the key, the token or message content.
 */
@Component
public class GmailClient {

    static final String SEND_SCOPE = "https://www.googleapis.com/auth/gmail.send";
    static final String READ_SCOPE = "https://www.googleapis.com/auth/gmail.readonly";

    private record Token(String value, Instant expiresAt) {
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Token> tokens = new ConcurrentHashMap<>();
    private final String apiBase;
    private final String tokenUri;

    public GmailClient(@Value("${app.email.gmail-base-url:https://gmail.googleapis.com}") String apiBase,
                       @Value("${app.email.google-token-uri:https://oauth2.googleapis.com/token}") String tokenUri) {
        this.apiBase = apiBase;
        this.tokenUri = tokenUri;
    }

    String accessToken(String serviceAccountJson, String mailbox, String scope) throws IOException {
        String key = Integer.toHexString(serviceAccountJson.hashCode()) + "|" + mailbox + "|" + scope;
        Token cached = tokens.get(key);
        if (cached != null && Instant.now().isBefore(cached.expiresAt())) return cached.value();
        JsonNode account = json.readTree(serviceAccountJson);
        long now = Instant.now().getEpochSecond();
        String claims = json.writeValueAsString(Map.of("iss", account.path("client_email").asText(), "sub", mailbox,
                "scope", scope, "aud", tokenUri, "iat", now, "exp", now + 3600));
        String input = encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))
                + "." + encode(claims.getBytes(StandardCharsets.UTF_8));
        String jwt;
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(privateKey(account.path("private_key").asText()));
            signature.update(input.getBytes(StandardCharsets.UTF_8));
            jwt = input + "." + encode(signature.sign());
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("The service account private key is not readable");
        }
        String form = "grant_type=" + URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", StandardCharsets.UTF_8)
                + "&assertion=" + jwt;
        JsonNode response = call(HttpRequest.newBuilder(URI.create(tokenUri))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)));
        String token = response.path("access_token").asText();
        if (token.isEmpty()) throw new IOException("Google returned no access token");
        tokens.put(key, new Token(token, Instant.now().plusSeconds(response.path("expires_in").asLong(3600) - 60)));
        return token;
    }

    /** Sends a full RFC 822 message and returns Gmail's own id of it. */
    String send(String serviceAccountJson, String mailbox, byte[] rfc822) throws IOException {
        String token = accessToken(serviceAccountJson, mailbox, SEND_SCOPE);
        String body = json.writeValueAsString(Map.of("raw", encode(rfc822)));
        return call(authorized(apiBase + "/gmail/v1/users/me/messages/send", token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))).path("id").asText();
    }

    /** Same as {@link #send} through the media upload endpoint, for messages with files. */
    String upload(String serviceAccountJson, String mailbox, byte[] rfc822) throws IOException {
        String token = accessToken(serviceAccountJson, mailbox, SEND_SCOPE);
        return call(authorized(apiBase + "/upload/gmail/v1/users/me/messages/send?uploadType=media", token)
                .header("Content-Type", "message/rfc822")
                .POST(HttpRequest.BodyPublishers.ofByteArray(rfc822)), Duration.ofSeconds(120)).path("id").asText();
    }

    /** The Message-ID Gmail actually put on a sent message (it may replace ours); needs the read scope. */
    String messageIdHeader(String serviceAccountJson, String mailbox, String gmailId) throws IOException {
        String token = accessToken(serviceAccountJson, mailbox, READ_SCOPE);
        JsonNode m = call(authorized(apiBase + "/gmail/v1/users/me/messages/" + gmailId
                + "?format=metadata&metadataHeaders=Message-ID", token).GET());
        for (JsonNode h : m.path("payload").path("headers")) {
            if ("message-id".equalsIgnoreCase(h.path("name").asText())) return h.path("value").asText();
        }
        return null;
    }

    /** Ids of messages that arrived after the given time and were not sent by the mailbox itself. */
    List<String> receivedSince(String serviceAccountJson, String mailbox, Instant since) throws IOException {
        String token = accessToken(serviceAccountJson, mailbox, READ_SCOPE);
        String q = URLEncoder.encode("after:" + since.getEpochSecond() + " -from:me", StandardCharsets.UTF_8);
        List<String> ids = new ArrayList<>();
        String page = "";
        for (int i = 0; i < 10; i++) {
            JsonNode list = call(authorized(apiBase + "/gmail/v1/users/me/messages?maxResults=100&q=" + q + page, token).GET());
            list.path("messages").forEach(m -> ids.add(m.path("id").asText()));
            if (list.path("nextPageToken").asText().isEmpty()) break;
            page = "&pageToken=" + URLEncoder.encode(list.path("nextPageToken").asText(), StandardCharsets.UTF_8);
        }
        java.util.Collections.reverse(ids);
        return ids;
    }

    byte[] raw(String serviceAccountJson, String mailbox, String gmailId) throws IOException {
        String token = accessToken(serviceAccountJson, mailbox, READ_SCOPE);
        JsonNode m = call(authorized(apiBase + "/gmail/v1/users/me/messages/" + gmailId + "?format=raw", token).GET());
        return Base64.getUrlDecoder().decode(m.path("raw").asText());
    }

    private static HttpRequest.Builder authorized(String url, String token) {
        return HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token);
    }

    private JsonNode call(HttpRequest.Builder request) throws IOException {
        return call(request, Duration.ofSeconds(30));
    }

    private JsonNode call(HttpRequest.Builder request, Duration timeout) throws IOException {
        try {
            HttpResponse<String> res = http.send(request.timeout(timeout).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() / 100 != 2) {
                JsonNode error = res.body().startsWith("{") ? json.readTree(res.body()) : json.createObjectNode();
                String why = error.path("error").isTextual()
                        ? error.path("error").asText() + " " + error.path("error_description").asText()
                        : error.path("error").path("message").asText();
                throw new IOException("Google answered " + res.statusCode() + (why.isBlank() ? "" : ": " + why.strip()));
            }
            return json.readTree(res.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while calling Google");
        }
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static PrivateKey privateKey(String pem) throws java.security.GeneralSecurityException {
        byte[] der = Base64.getMimeDecoder().decode(pem.replaceAll("-----[A-Z ]+-----", ""));
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
    }
}
