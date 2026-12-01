package com.salonreview.signnow;

import com.salonreview.config.SeoCredentialCipher;
import com.salonreview.domain.SignNowConnection;
import com.salonreview.repo.SignNowConnectionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Real cipher, fake transport, in-memory row: no network and no database. */
class SignNowConnectionServiceTest {

    private static final String EMAIL = "typed-login@example.com";
    private static final String PASSWORD = "typed-password-123";

    private final SeoCredentialCipher cipher =
            new SeoCredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));
    private final AtomicReference<SignNowConnection> row = new AtomicReference<>();
    private final List<SignNowClient.Request> sent = new ArrayList<>();
    private SignNowClient.Response tokenAnswer;
    private int issued;
    private SignNowConnectionService service;

    @BeforeEach
    void setUp() {
        SignNowConnectionRepository repo = mock(SignNowConnectionRepository.class);
        when(repo.findById(1L)).thenAnswer(inv -> Optional.ofNullable(row.get()));
        when(repo.findForUpdate(1L)).thenAnswer(inv -> Optional.ofNullable(row.get()));
        when(repo.save(any())).thenAnswer(inv -> {
            row.set(inv.getArgument(0));
            return row.get();
        });
        SignNowClient client = new SignNowClient(request -> {
            sent.add(request);
            if (request.url().endsWith("/oauth2/token")) {
                if (tokenAnswer != null) return tokenAnswer;
                issued++;
                return new SignNowClient.Response(200, "{\"access_token\":\"access-" + issued
                        + "\",\"refresh_token\":\"refresh-" + issued + "\"}");
            }
            if (request.url().endsWith("/user")) {
                return new SignNowClient.Response(200, "{\"primary_email\":\"account@example.com\"}");
            }
            if (request.url().endsWith("/user/folder")) {
                return new SignNowClient.Response(200, "{\"id\":\"root\",\"folders\":[]}");
            }
            if (request.url().contains("/folder/root")) {
                return new SignNowClient.Response(200,
                        "{\"documents\":[{\"id\":\"1\",\"type\":\"template\",\"document_name\":\"Agreement\"}]}");
            }
            return new SignNowClient.Response(404, "{}");
        });
        service = new SignNowConnectionService(repo, cipher, client, mock(PlatformTransactionManager.class));
    }

    private static SignNowConnectionService.Update update(SignNowEnvironment env, String id, String secret,
                                                           String email, String password) {
        return new SignNowConnectionService.Update(env, id, secret, email, password);
    }

    private SignNowConnection connect() {
        return service.save(1L, update(null, "client-id-abcd", "client-secret-wxyz", EMAIL, PASSWORD));
    }

    @Test
    @DisplayName("exchange stores only encrypted secrets; the typed email and password are not kept")
    void exchangeStoresOnlyEncryptedRefreshToken() {
        SignNowConnection saved = connect();

        assertThat(saved.getEnvironment()).isEqualTo(SignNowEnvironment.SANDBOX);
        assertThat(saved.getClientSecretEncrypted()).doesNotContain("client-secret-wxyz");
        assertThat(cipher.decrypt(saved.getClientSecretEncrypted())).isEqualTo("client-secret-wxyz");
        assertThat(cipher.decrypt(saved.getRefreshTokenEncrypted())).isEqualTo("refresh-1");
        assertThat(saved.getAccountEmail()).isEqualTo("account@example.com");
        assertThat(saved.getConnectedAt()).isNotNull();
        assertThat(List.of(saved.getClientId(), saved.getClientSecretEncrypted(), saved.getRefreshTokenEncrypted(),
                saved.getAccountEmail())).noneMatch(v -> v.contains(PASSWORD) || v.contains(EMAIL) || v.contains("access-"));
        assertThat(update(null, "i", "s", EMAIL, PASSWORD).toString()).doesNotContain(PASSWORD, EMAIL);
    }

    @Test
    @DisplayName("masks show the last 4 characters only")
    void masks() {
        SignNowConnection saved = connect();

        assertThat(service.maskedClientSecret(saved)).isEqualTo("••••wxyz");
        assertThat(SignNowConnectionService.mask(saved.getClientId())).isEqualTo("••••abcd");
        assertThat(SignNowConnectionService.mask("abc")).isEqualTo("••••");
        assertThat(SignNowConnectionService.mask(null)).isNull();
    }

    @Test
    @DisplayName("blank fields keep the stored values and the connection")
    void blankKeepsExisting() {
        SignNowConnection first = connect();
        String secret = first.getClientSecretEncrypted();
        String refresh = first.getRefreshTokenEncrypted();

        SignNowConnection saved = service.save(1L, update(SignNowEnvironment.SANDBOX, "", "  ", "", ""));

        assertThat(saved.getClientId()).isEqualTo("client-id-abcd");
        assertThat(saved.getClientSecretEncrypted()).isEqualTo(secret);
        assertThat(saved.getRefreshTokenEncrypted()).isEqualTo(refresh);
        assertThat(sent.stream().filter(r -> r.url().endsWith("/oauth2/token"))).hasSize(1);
    }

    @Test
    @DisplayName("switching environment without signing in again disconnects")
    void environmentChangeDisconnects() {
        connect();

        SignNowConnection saved = service.save(1L, update(SignNowEnvironment.PRODUCTION, null, null, null, null));

        assertThat(saved.getEnvironment()).isEqualTo(SignNowEnvironment.PRODUCTION);
        assertThat(saved.getRefreshTokenEncrypted()).isNull();
        assertThat(saved.getConnectedAt()).isNull();
        assertThat(saved.getClientSecretEncrypted()).isNotNull();
    }

    @Test
    @DisplayName("a rejected exchange saves nothing and explains why")
    void rejectedExchangeSavesNothing() {
        tokenAnswer = new SignNowClient.Response(400, "{\"error\":\"invalid_client\"}");

        assertThatThrownBy(this::connect)
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Client ID or Client Secret")
                .hasMessageContaining("sandbox")
                .hasMessageNotContaining(PASSWORD);
        assertThat(row.get()).isNull();
    }

    @Test
    @DisplayName("first save needs client id and secret; email and password go together")
    void requiredFields() {
        assertThatThrownBy(() -> service.save(1L, update(null, null, "s", null, null)))
                .hasMessageContaining("Client ID is required");
        assertThatThrownBy(() -> service.save(1L, update(null, "i", null, null, null)))
                .hasMessageContaining("Client Secret is required");
        assertThatThrownBy(() -> service.save(1L, update(null, "i", "s", EMAIL, null)))
                .hasMessageContaining("both email and password");
        assertThat(sent).isEmpty();
    }

    @Test
    @DisplayName("access token comes from the refresh token and the rotated one is stored")
    void refreshRotates() {
        connect();

        assertThat(service.accessToken(1L)).isEqualTo("access-2");
        assertThat(cipher.decrypt(row.get().getRefreshTokenEncrypted())).isEqualTo("refresh-2");
        assertThat(sent.get(sent.size() - 1).body()).contains("grant_type=refresh_token", "refresh_token=refresh-1");
    }

    @Test
    @DisplayName("test connection reports account and template names")
    void checkSucceeds() {
        connect();

        SignNowConnectionService.CheckResult result = service.check(1L);

        assertThat(result.ok()).isTrue();
        assertThat(result.accountEmail()).isEqualTo("account@example.com");
        assertThat(result.templateNames()).containsExactly("Agreement");
        assertThat(row.get().getLastCheckedAt()).isNotNull();
        assertThat(row.get().getLastError()).isNull();
    }

    @Test
    @DisplayName("an expired sign-in is reported and remembered, the token is left alone")
    void checkFails() {
        connect();
        String refresh = row.get().getRefreshTokenEncrypted();
        tokenAnswer = new SignNowClient.Response(400, "{\"error\":\"invalid_grant\"}");

        SignNowConnectionService.CheckResult result = service.check(1L);

        assertThat(result.ok()).isFalse();
        assertThat(result.message()).contains("expired or was revoked");
        assertThat(row.get().getLastError()).isEqualTo(result.message());
        assertThat(row.get().getRefreshTokenEncrypted()).isEqualTo(refresh);
    }

    @Test
    @DisplayName("test connection before connecting says so")
    void checkNotConnected() {
        SignNowConnectionService.CheckResult result = service.check(1L);

        assertThat(result.ok()).isFalse();
        assertThat(result.message()).contains("not connected");
        assertThat(sent).isEmpty();
    }
}
