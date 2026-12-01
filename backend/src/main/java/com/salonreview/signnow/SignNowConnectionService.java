package com.salonreview.signnow;

import com.salonreview.config.SeoCredentialCipher;
import com.salonreview.domain.SignNowConnection;
import com.salonreview.repo.SignNowConnectionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The owner's SignNow settings. Same conventions as {@code SeoConnectionService}: a blank field
 * keeps the stored value, secrets are encrypted at rest and no plaintext ever reaches a DTO or a
 * log line. The email and password are spent on one token exchange and dropped; only the refresh
 * token is kept.
 */
@Service
public class SignNowConnectionService {

    private final SignNowConnectionRepository repo;
    private final SeoCredentialCipher cipher;
    private final SignNowClient client;
    private final TransactionTemplate tx;

    public SignNowConnectionService(SignNowConnectionRepository repo, SeoCredentialCipher cipher,
                                    SignNowClient client, PlatformTransactionManager transactionManager) {
        this.repo = repo;
        this.cipher = cipher;
        this.client = client;
        this.tx = new TransactionTemplate(transactionManager);
    }

    public record Update(SignNowEnvironment environment, String clientId, String clientSecret,
                         String email, String password) {
        @Override
        public String toString() {
            return "Update[environment=" + environment + ", credentials hidden]";
        }
    }

    public record CheckResult(boolean ok, String message, String accountEmail, List<String> templateNames) {
    }

    public Optional<SignNowConnection> get(Long businessId) {
        return repo.findById(businessId);
    }

    /** Last 4 characters only, same convention as the other credential forms. */
    public static String mask(String value) {
        if (value == null) return null;
        return value.length() <= 4 ? "••••" : "••••" + value.substring(value.length() - 4);
    }

    public String maskedClientSecret(SignNowConnection c) {
        if (c.getClientSecretEncrypted() == null) return null;
        try {
            return mask(cipher.decrypt(c.getClientSecretEncrypted()));
        } catch (IllegalStateException e) {
            // Unreadable with the current key: the page must still load so it can be re-entered.
            return "••••";
        }
    }

    /**
     * Saves the settings and, when an email and password are given, exchanges them for a refresh
     * token. A rejected exchange saves nothing. Changing the environment or the Client ID without
     * signing in again drops the old refresh token, which belongs to the previous app.
     */
    public SignNowConnection save(Long businessId, Update update) {
        if (!cipher.isConfigured()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Credential encryption is not configured on the server");
        }
        SignNowConnection existing = repo.findById(businessId).orElse(null);

        SignNowEnvironment environment = update.environment() != null ? update.environment()
                : existing != null ? existing.getEnvironment() : SignNowEnvironment.SANDBOX;
        String clientId = trimmed(update.clientId());
        if (clientId == null && existing != null) clientId = existing.getClientId();
        String newSecret = trimmed(update.clientSecret());
        if (clientId == null) {
            throw badRequest("Client ID is required");
        }
        if (newSecret == null && (existing == null || existing.getClientSecretEncrypted() == null)) {
            throw badRequest("Client Secret is required");
        }

        String email = trimmed(update.email());
        // Not trimmed: spaces can be part of a password.
        String password = update.password() == null || update.password().isEmpty() ? null : update.password();
        if ((email == null) != (password == null)) {
            throw badRequest("Enter both email and password to connect, or leave both blank");
        }

        SignNowClient.Tokens tokens = null;
        String accountEmail = null;
        if (email != null) {
            String secret = newSecret != null ? newSecret : cipher.decrypt(existing.getClientSecretEncrypted());
            try {
                tokens = client.passwordGrant(environment, clientId, secret, email, password);
            } catch (SignNowException e) {
                throw badRequest(explain(e, environment, "SignNow rejected the email or password"));
            }
            try {
                accountEmail = client.userEmail(environment, tokens.accessToken());
            } catch (SignNowException e) {
                accountEmail = null; // display only; "Test connection" reads it again
            }
        }

        String finalClientId = clientId;
        SignNowClient.Tokens finalTokens = tokens;
        String finalAccountEmail = accountEmail;
        return tx.execute(status -> {
            SignNowConnection c = repo.findForUpdate(businessId)
                    .orElseGet(() -> SignNowConnection.builder().businessId(businessId).build());
            boolean appChanged = c.getEnvironment() != environment || !Objects.equals(c.getClientId(), finalClientId);
            // A new sign-in may be a different SignNow account: its template must be created again.
            boolean accountChanged = finalTokens != null && finalAccountEmail != null
                    && c.getAccountEmail() != null && !c.getAccountEmail().equalsIgnoreCase(finalAccountEmail);
            if (appChanged || accountChanged) {
                c.setAgreementTemplateId(null);
                c.setAgreementTemplateVersion(null);
                c.setAgreementTemplateCreatedAt(null);
            }
            c.setEnvironment(environment);
            c.setClientId(finalClientId);
            if (newSecret != null) c.setClientSecretEncrypted(cipher.encrypt(newSecret));
            if (finalTokens != null) {
                c.setRefreshTokenEncrypted(cipher.encrypt(finalTokens.refreshToken()));
                c.setAccountEmail(finalAccountEmail);
                c.setConnectedAt(Instant.now());
                c.setLastCheckedAt(null);
                c.setLastError(null);
            } else if (appChanged) {
                c.setRefreshTokenEncrypted(null);
                c.setAccountEmail(null);
                c.setConnectedAt(null);
                c.setLastCheckedAt(null);
                c.setLastError(null);
            }
            return repo.save(c);
        });
    }

    /** A fresh access token for the saved connection. A rotated refresh token is committed before
     * this returns, whatever happens to the caller afterwards. */
    public String accessToken(Long businessId) {
        return session(businessId).accessToken();
    }

    /** An access token together with the environment it belongs to. */
    public record Session(SignNowEnvironment environment, String accessToken) {
        @Override
        public String toString() {
            return "Session[" + environment + "]";
        }
    }

    /** A fresh access token for the saved connection. A rotated refresh token is committed before
     * this returns, whatever happens to the caller afterwards. */
    public Session session(Long businessId) {
        TransactionTemplate own = new TransactionTemplate(tx.getTransactionManager());
        own.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        return own.execute(status -> {
            SignNowConnection c = repo.findForUpdate(businessId).orElse(null);
            if (c == null || c.getRefreshTokenEncrypted() == null) {
                throw new SignNowException(0, "SignNow is not connected. Enter email and password and save first");
            }
            SignNowClient.Tokens tokens = client.refresh(c.getEnvironment(), c.getClientId(),
                    cipher.decrypt(c.getClientSecretEncrypted()), cipher.decrypt(c.getRefreshTokenEncrypted()));
            if (tokens.refreshToken() != null) {
                c.setRefreshTokenEncrypted(cipher.encrypt(tokens.refreshToken()));
                repo.save(c);
            }
            return new Session(c.getEnvironment(), tokens.accessToken());
        });
    }

    /** "Test connection": refresh, {@code GET /user}, list templates. Never throws for a SignNow
     * failure; the outcome is returned and remembered. */
    public CheckResult check(Long businessId) {
        String accountEmail = null;
        CheckResult result;
        SignNowEnvironment env = repo.findById(businessId).map(SignNowConnection::getEnvironment)
                .orElse(SignNowEnvironment.SANDBOX);
        try {
            Session session = session(businessId);
            try {
                accountEmail = client.userEmail(session.environment(), session.accessToken());
            } catch (SignNowException e) {
                accountEmail = null; // display only
            }
            try {
                List<String> names = client.templates(session.environment(), session.accessToken()).stream()
                        .map(t -> t.group() ? t.name() + " (template group)" : t.name())
                        .sorted(String.CASE_INSENSITIVE_ORDER)
                        .toList();
                result = new CheckResult(true, "Connection works. Templates found: " + names.size(), accountEmail, names);
            } catch (SignNowException e) {
                result = new CheckResult(false, "Signed in, but the template list could not be read: " + e.getMessage(),
                        accountEmail, List.of());
            }
        } catch (SignNowException e) {
            result = new CheckResult(false, explain(e, env,
                    "The saved sign-in has expired or was revoked. Enter email and password again"),
                    accountEmail, List.of());
        } catch (IllegalStateException e) {
            result = new CheckResult(false,
                    "Saved credentials could not be read. Enter them again and save", null, List.of());
        }
        remember(businessId, result);
        return result;
    }

    private void remember(Long businessId, CheckResult result) {
        tx.executeWithoutResult(status -> repo.findForUpdate(businessId).ifPresent(c -> {
            c.setLastCheckedAt(Instant.now());
            c.setLastError(result.ok() ? null : result.message());
            if (result.accountEmail() != null) c.setAccountEmail(result.accountEmail());
            repo.save(c);
        }));
    }

    private static String explain(SignNowException e, SignNowEnvironment env, String invalidGrant) {
        String message = e.getMessage();
        if (message.contains("invalid_client")) {
            return "SignNow rejected the Client ID or Client Secret for the "
                    + env.name().toLowerCase() + " environment (" + message + ")";
        }
        if (message.contains("invalid_grant") || message.contains("invalid_request")
                || message.contains("invalid_token")) {
            return invalidGrant + " (" + message + ")";
        }
        return message;
    }

    private static String trimmed(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
