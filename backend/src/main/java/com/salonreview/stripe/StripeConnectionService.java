package com.salonreview.stripe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.config.SeoCredentialCipher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The owner's Stripe keys for Academy payments. A blank field keeps the stored key, keys are encrypted at rest and
 * no plaintext reaches a DTO or a log line. Test and live keys are kept apart; the key's own prefix decides which
 * slot it belongs to, so a live key can never be saved as a test key by mistake.
 */
@Service
public class StripeConnectionService {

    public enum Mode { TEST, LIVE }

    public record Settings(Mode activeMode, String testKeyMasked, String liveKeyMasked, String accountName,
                           Mode checkedMode, Instant lastCheckedAt, String lastError, boolean liveInvoicesEnabled) {
    }

    public record Update(Mode activeMode, String testKey, String liveKey) {
        @Override
        public String toString() {
            return "Update[activeMode=" + activeMode + ", keys hidden]";
        }
    }

    /** One thing the connected key may do: {@code ok} false means Stripe refused it (permission missing). */
    public record Permission(String name, boolean ok) {
    }

    public record CheckResult(boolean ok, String message, String accountName, Mode mode, List<Permission> permissions) {
    }

    /** What the app needs the key for, by Stripe path; "write" ones are only checked through their read twin. */
    static final List<String[]> CHECKS = List.of(
            new String[]{"Customers", "/v1/customers?limit=1"},
            new String[]{"Charges", "/v1/charges?limit=1"},
            new String[]{"Payment intents", "/v1/payment_intents?limit=1"},
            new String[]{"Invoices", "/v1/invoices?limit=1"},
            new String[]{"Checkout sessions", "/v1/checkout/sessions?limit=1"},
            new String[]{"Payment links", "/v1/payment_links?limit=1"},
            new String[]{"Products", "/v1/products?limit=1"},
            new String[]{"Prices", "/v1/prices?limit=1"},
            new String[]{"Events", "/v1/events?limit=1"});

    private final JdbcTemplate jdbc;
    private final SeoCredentialCipher cipher;
    private final StripeApi api;
    private final ObjectMapper json = new ObjectMapper();

    public StripeConnectionService(JdbcTemplate jdbc, SeoCredentialCipher cipher, StripeApi api) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.api = api;
    }

    /** Last 4 characters only. */
    public static String mask(String value) {
        if (value == null) return null;
        return value.length() <= 4 ? "••••" : "••••" + value.substring(value.length() - 4);
    }

    /** {@code rk_test_}, {@code sk_test_}: test; {@code rk_live_}, {@code sk_live_}: live; anything else is refused. */
    static Optional<Mode> modeOf(String key) {
        if (key == null) return Optional.empty();
        if (key.startsWith("rk_test_") || key.startsWith("sk_test_")) return Optional.of(Mode.TEST);
        if (key.startsWith("rk_live_") || key.startsWith("sk_live_")) return Optional.of(Mode.LIVE);
        return Optional.empty();
    }

    public Settings get(long businessId) {
        return jdbc.query("SELECT active_mode, test_key_encrypted, live_key_encrypted, account_name, checked_mode, "
                        + "last_checked_at, last_error, live_invoices_enabled FROM stripe_connection WHERE business_id = ?",
                rs -> {
                    if (!rs.next()) return new Settings(Mode.TEST, null, null, null, null, null, null, false);
                    Timestamp checked = rs.getTimestamp(6);
                    return new Settings(Mode.valueOf(rs.getString(1)), maskedOf(rs.getString(2)), maskedOf(rs.getString(3)),
                            rs.getString(4), rs.getString(5) == null ? null : Mode.valueOf(rs.getString(5)),
                            checked == null ? null : checked.toInstant(), rs.getString(7), rs.getBoolean(8));
                }, businessId);
    }

    private String maskedOf(String encrypted) {
        if (encrypted == null) return null;
        try {
            return mask(cipher.decrypt(encrypted));
        } catch (IllegalStateException e) {
            return "••••"; // unreadable with the current server key: the page still loads so the key can be re-entered
        }
    }

    public Settings save(long businessId, Update update) {
        if (!cipher.isConfigured()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Credential encryption is not configured on the server");
        }
        String testKey = trimmed(update.testKey());
        String liveKey = trimmed(update.liveKey());
        if (testKey != null && modeOf(testKey).orElse(null) != Mode.TEST) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The test key must start with rk_test_ or sk_test_. Copy it from Stripe in Test mode.");
        }
        if (liveKey != null && modeOf(liveKey).orElse(null) != Mode.LIVE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The live key must start with rk_live_ or sk_live_. Copy it from Stripe with Test mode off.");
        }
        Settings existing = get(businessId);
        Mode active = update.activeMode() != null ? update.activeMode() : existing.activeMode();
        boolean testSet = testKey != null || existing.testKeyMasked() != null;
        boolean liveSet = liveKey != null || existing.liveKeyMasked() != null;
        if ((active == Mode.TEST && !testSet) || (active == Mode.LIVE && !liveSet)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Save the " + (active == Mode.TEST ? "test" : "live") + " key before using that mode");
        }
        jdbc.update("""
                INSERT INTO stripe_connection (business_id, active_mode, test_key_encrypted, live_key_encrypted)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (business_id) DO UPDATE SET active_mode = EXCLUDED.active_mode,
                    test_key_encrypted = COALESCE(EXCLUDED.test_key_encrypted, stripe_connection.test_key_encrypted),
                    live_key_encrypted = COALESCE(EXCLUDED.live_key_encrypted, stripe_connection.live_key_encrypted),
                    account_name = CASE WHEN EXCLUDED.test_key_encrypted IS NOT NULL OR EXCLUDED.live_key_encrypted IS NOT NULL
                                        THEN NULL ELSE stripe_connection.account_name END,
                    checked_mode = CASE WHEN EXCLUDED.test_key_encrypted IS NOT NULL OR EXCLUDED.live_key_encrypted IS NOT NULL
                                        THEN NULL ELSE stripe_connection.checked_mode END,
                    last_error = NULL
                """, businessId, active.name(), testKey == null ? null : cipher.encrypt(testKey),
                liveKey == null ? null : cipher.encrypt(liveKey));
        return get(businessId);
    }

    /** What the webhook block of the settings page shows; secrets only as their last 4 characters. */
    public record Webhook(String testSecretMasked, String liveSecretMasked, Instant lastEventAt) {
    }

    /** A signing secret of one business, for checking an incoming event. */
    record WebhookSecret(long businessId, Mode mode, String secret) {
    }

    public Webhook webhook(long businessId) {
        return jdbc.query("SELECT test_webhook_secret_encrypted, live_webhook_secret_encrypted, last_webhook_at "
                        + "FROM stripe_connection WHERE business_id = ?",
                rs -> {
                    if (!rs.next()) return new Webhook(null, null, null);
                    Timestamp at = rs.getTimestamp(3);
                    return new Webhook(maskedOf(rs.getString(1)), maskedOf(rs.getString(2)),
                            at == null ? null : at.toInstant());
                }, businessId);
    }

    /** A blank field keeps the saved secret. */
    public Webhook saveWebhook(long businessId, String testSecret, String liveSecret) {
        String test = trimmed(testSecret);
        String live = trimmed(liveSecret);
        for (String secret : new String[]{test, live}) {
            if (secret != null && !secret.startsWith("whsec_")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The signing secret starts with whsec_");
            }
        }
        int updated = jdbc.update("UPDATE stripe_connection SET "
                        + "test_webhook_secret_encrypted = COALESCE(?, test_webhook_secret_encrypted), "
                        + "live_webhook_secret_encrypted = COALESCE(?, live_webhook_secret_encrypted) WHERE business_id = ?",
                test == null ? null : cipher.encrypt(test), live == null ? null : cipher.encrypt(live), businessId);
        if (updated == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Save a Stripe key first");
        return webhook(businessId);
    }

    List<WebhookSecret> webhookSecrets() {
        List<WebhookSecret> out = new ArrayList<>();
        jdbc.query("SELECT business_id, test_webhook_secret_encrypted, live_webhook_secret_encrypted FROM stripe_connection",
                rs -> {
                    for (Mode mode : Mode.values()) {
                        String encrypted = rs.getString(mode == Mode.TEST ? 2 : 3);
                        if (encrypted == null) continue;
                        try {
                            out.add(new WebhookSecret(rs.getLong(1), mode, cipher.decrypt(encrypted)));
                        } catch (IllegalStateException ignored) {
                            // unreadable with the current server key: the owner saves it again
                        }
                    }
                });
        return out;
    }

    /** The owner's switch for invoices to real students (live mode). Needs a saved live key. */
    public Settings setLiveInvoices(long businessId, boolean enabled) {
        if (enabled && get(businessId).liveKeyMasked() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Save the live key before turning on live invoices");
        }
        jdbc.update("UPDATE stripe_connection SET live_invoices_enabled = ? WHERE business_id = ?", enabled, businessId);
        return get(businessId);
    }

    public boolean liveInvoicesEnabled(long businessId) {
        return get(businessId).liveInvoicesEnabled();
    }

    /** The decrypted key of the active mode, for the code that talks to Stripe; empty when none is saved. */
    public Optional<String> activeKey(long businessId) {
        return jdbc.query("SELECT active_mode, test_key_encrypted, live_key_encrypted FROM stripe_connection WHERE business_id = ?",
                rs -> {
                    if (!rs.next()) return Optional.<String>empty();
                    String encrypted = "LIVE".equals(rs.getString(1)) ? rs.getString(3) : rs.getString(2);
                    return encrypted == null ? Optional.<String>empty() : Optional.of(cipher.decrypt(encrypted));
                }, businessId);
    }

    /** Calls Stripe with the active key: who the account is, and which of the needed things the key may read. */
    public CheckResult check(long businessId) {
        Settings settings = get(businessId);
        Optional<String> key = activeKey(businessId);
        if (key.isEmpty()) return record(businessId, settings.activeMode(), null, false, "No key saved for this mode yet", List.of());
        Mode mode = settings.activeMode();
        StripeApi.Response account = api.get(key.get(), "/v1/account");
        String name = null;
        if (account.status() == 200) {
            try {
                JsonNode n = json.readTree(account.body());
                name = textOrNull(n.path("settings").path("dashboard").path("display_name"));
                if (name == null) name = textOrNull(n.path("business_profile").path("name"));
                if (name == null) name = textOrNull(n.path("id"));
            } catch (java.io.IOException ignored) {
                // the key works; the name is only a nicety
            }
        } else if (account.status() == 401) {
            return record(businessId, mode, null, false, "Stripe rejected this key. Check that it was copied whole.", List.of());
        } else if (account.status() == 0) {
            return record(businessId, mode, null, false, "Could not reach Stripe. Try again in a minute.", List.of());
        }
        List<Permission> permissions = new ArrayList<>();
        for (String[] check : CHECKS) {
            permissions.add(new Permission(check[0], api.get(key.get(), check[1]).status() == 200));
        }
        boolean anyAllowed = permissions.stream().anyMatch(Permission::ok);
        if (account.status() != 200 && !anyAllowed) {
            return record(businessId, mode, null, false, "Stripe refused every request. The key has no permissions.", permissions);
        }
        String message = permissions.stream().allMatch(Permission::ok)
                ? "Connected. The key can read everything the app needs."
                : "Connected. Some permissions are missing, see the list.";
        return record(businessId, mode, name, true, message, permissions);
    }

    private CheckResult record(long businessId, Mode mode, String name, boolean ok, String message, List<Permission> permissions) {
        jdbc.update("UPDATE stripe_connection SET account_name = ?, checked_mode = ?, last_checked_at = now(), last_error = ? WHERE business_id = ?",
                name, ok ? mode.name() : null, ok ? null : message, businessId);
        return new CheckResult(ok, message, name, mode, permissions);
    }

    private static String textOrNull(JsonNode n) {
        return n.isMissingNode() || n.isNull() || n.asText().isBlank() ? null : n.asText();
    }

    private static String trimmed(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
