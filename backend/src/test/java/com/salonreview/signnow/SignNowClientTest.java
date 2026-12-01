package com.salonreview.signnow;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SignNowClientTest {

    private final List<SignNowClient.Request> sent = java.util.Collections.synchronizedList(new ArrayList<>());

    private SignNowClient client(Function<SignNowClient.Request, SignNowClient.Response> answer) {
        return new SignNowClient(request -> {
            sent.add(request);
            return answer.apply(request);
        });
    }

    private static SignNowClient.Response ok(String body) {
        return new SignNowClient.Response(200, body);
    }

    @Test
    @DisplayName("development and live apps share one base URL")
    void baseUrlByEnvironment() {
        SignNowClient client = client(r -> ok("{\"access_token\":\"a\",\"refresh_token\":\"r\"}"));

        client.passwordGrant(SignNowEnvironment.SANDBOX, "id", "secret", "o@example.com", "pw");
        client.refresh(SignNowEnvironment.PRODUCTION, "id", "secret", "r");

        assertThat(sent.get(0).url()).isEqualTo("https://api.signnow.com/oauth2/token");
        assertThat(sent.get(1).url()).isEqualTo("https://api.signnow.com/oauth2/token");
    }

    @Test
    @DisplayName("password grant: Basic client credentials, form body with encoded email and password")
    void passwordGrantRequest() {
        SignNowClient client = client(r -> ok("{\"access_token\":\"acc\",\"refresh_token\":\"ref\"}"));

        SignNowClient.Tokens tokens = client.passwordGrant(SignNowEnvironment.SANDBOX, "my-id", "my-secret",
                "o+x@example.com", "p&ss=word 1");

        assertThat(tokens.accessToken()).isEqualTo("acc");
        assertThat(tokens.refreshToken()).isEqualTo("ref");
        SignNowClient.Request request = sent.get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.headers().get("Authorization")).isEqualTo("Basic "
                + Base64.getEncoder().encodeToString("my-id:my-secret".getBytes(StandardCharsets.UTF_8)));
        assertThat(request.headers().get("Content-Type")).isEqualTo("application/x-www-form-urlencoded");
        assertThat(URLDecoder.decode(request.body(), StandardCharsets.UTF_8))
                .contains("grant_type=password", "username=o+x@example.com", "password=p&ss=word 1");
        assertThat(request.body()).contains("password=p%26ss%3Dword+1");
    }

    @Test
    @DisplayName("errors and toString never carry credentials or tokens")
    void secretsAreHidden() {
        SignNowClient client = client(r -> new SignNowClient.Response(400,
                "{\"error\":\"invalid_grant\",\"error_description\":\"bad hunter2-password for o@example.com\"}"));

        assertThatThrownBy(() -> client.passwordGrant(SignNowEnvironment.SANDBOX, "id", "top-secret",
                "o@example.com", "hunter2-password"))
                .isInstanceOf(SignNowException.class)
                .hasMessageContaining("invalid_grant")
                .hasMessageNotContaining("hunter2-password")
                .hasMessageNotContaining("o@example.com");
        assertThat(sent.get(0).toString()).doesNotContain("hunter2", "Basic");
        assertThat(new SignNowClient.Tokens("acc-token", "ref-token").toString()).doesNotContain("token-", "acc-", "ref-");
    }

    @Test
    @DisplayName("a network failure becomes a readable error with status 0")
    void networkFailure() {
        SignNowClient client = new SignNowClient(r -> {
            throw new java.net.ConnectException("boom");
        });

        assertThatThrownBy(() -> client.userEmail(SignNowEnvironment.SANDBOX, "a"))
                .isInstanceOfSatisfying(SignNowException.class, e -> assertThat(e.status()).isZero())
                .hasMessageContaining("Could not reach SignNow");
    }

    @Test
    @DisplayName("templates: folders (trash skipped) plus template groups, deduplicated")
    void templates() {
        SignNowClient client = client(r -> {
            if (r.url().endsWith("/user/folder")) {
                return ok("{\"id\":\"root\",\"folders\":[{\"id\":\"tpl\",\"name\":\"Templates\"},"
                        + "{\"id\":\"bin\",\"name\":\"Trash Bin\"},{\"id\":\"locked\",\"name\":\"Team\"}]}");
            }
            if (r.url().contains("/folder/root?")) {
                return ok("{\"documents\":[{\"id\":\"1\",\"type\":\"template\",\"document_name\":\"Agreement\"},"
                        + "{\"id\":\"2\",\"type\":\"document\",\"document_name\":\"Signed copy\"}]}");
            }
            if (r.url().contains("/folder/tpl?")) {
                return ok("{\"documents\":[{\"id\":\"1\",\"type\":\"template\",\"document_name\":\"Agreement\"},"
                        + "{\"id\":\"3\",\"template\":true,\"document_name\":\"Waiver\"}]}");
            }
            if (r.url().contains("/folder/locked?")) return new SignNowClient.Response(403, "{}");
            return ok("{\"document_group_templates\":[{\"template_group_id\":\"g\",\"template_group_name\":\"Pack\"}],"
                    + "\"document_group_template_total_count\":1}");
        });

        List<SignNowClient.Template> templates = client.templates(SignNowEnvironment.SANDBOX, "acc");

        assertThat(templates).extracting(SignNowClient.Template::name).containsExactly("Agreement", "Pack", "Waiver");
        assertThat(sent).noneMatch(r -> r.url().contains("/folder/bin"));
        assertThat(sent).allMatch(r -> r.headers().get("Authorization").equals("Bearer acc"));
    }
}
