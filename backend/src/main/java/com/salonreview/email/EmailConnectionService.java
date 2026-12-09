package com.salonreview.email;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.config.SeoCredentialCipher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Each business's mailbox for the Messages inbox. Secrets are encrypted at rest, a blank field keeps the stored one,
 * and no plaintext reaches a DTO or a log line.
 */
@Service
public class EmailConnectionService {

    public record Settings(Mailbox.Provider provider, String fromAddress, String fromName, String signature,
                           String serviceAccountEmail, String serviceAccountClientId, boolean passwordSaved,
                           String smtpHost, Integer smtpPort, String imapHost, Integer imapPort, boolean sendingEnabled,
                           int dailyLimit, Instant lastCheckedAt, String sendError, String receiveError,
                           Instant lastPolledAt) {
    }

    public record Update(Mailbox.Provider provider, String fromAddress, String fromName, String signature,
                         String serviceAccountJson, String password, String smtpHost, Integer smtpPort,
                         String imapHost, Integer imapPort, Boolean sendingEnabled, Integer dailyLimit) {
        @Override
        public String toString() {
            return "Update[provider=" + provider + ", secrets hidden]";
        }
    }

    public record CheckResult(boolean sendOk, String sendMessage, boolean receiveOk, String receiveMessage) {
    }

    private final JdbcTemplate jdbc;
    private final SeoCredentialCipher cipher;
    private final MailGateway gateway;
    private final ObjectMapper json = new ObjectMapper();

    public EmailConnectionService(JdbcTemplate jdbc, SeoCredentialCipher cipher, MailGateway gateway) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.gateway = gateway;
    }

    private record Row(Mailbox.Provider provider, String fromAddress, String fromName, String signature, String sa,
                       String smtpHost, Integer smtpPort, String imapHost, Integer imapPort, String password,
                       boolean sendingEnabled, int dailyLimit, Instant checkedAt, String sendError,
                       String receiveError, Instant polledAt) {
    }

    private Optional<Row> row(long businessId) {
        return jdbc.query("SELECT * FROM email_connection WHERE business_id = ?", (rs, i) -> new Row(
                Mailbox.Provider.valueOf(rs.getString("provider")), rs.getString("from_address"), rs.getString("from_name"),
                rs.getString("signature"), rs.getString("gmail_service_account_encrypted"), rs.getString("smtp_host"),
                (Integer) rs.getObject("smtp_port"), rs.getString("imap_host"), (Integer) rs.getObject("imap_port"),
                rs.getString("mail_password_encrypted"), rs.getBoolean("sending_enabled"), rs.getInt("daily_limit"),
                instant(rs.getTimestamp("last_checked_at")), rs.getString("send_error"), rs.getString("receive_error"),
                instant(rs.getTimestamp("last_polled_at"))), businessId).stream().findFirst();
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    public Settings get(long businessId) {
        Row r = row(businessId).orElse(null);
        if (r == null) {
            return new Settings(Mailbox.Provider.SMTP, null, null, null, null, null, false, null, null, null, null,
                    false, 40, null, null, null, null);
        }
        String saEmail = null;
        String clientId = null;
        if (r.sa() != null) {
            try {
                JsonNode sa = json.readTree(cipher.decrypt(r.sa()));
                saEmail = sa.path("client_email").asText(null);
                clientId = sa.path("client_id").asText(null);
            } catch (Exception e) {
                saEmail = "saved, but unreadable with the current server key";
            }
        }
        return new Settings(r.provider(), r.fromAddress(), r.fromName(), r.signature(), saEmail, clientId,
                r.password() != null, r.smtpHost(), r.smtpPort(), r.imapHost(), r.imapPort(), r.sendingEnabled(),
                r.dailyLimit(), r.checkedAt(), r.sendError(), r.receiveError(), r.polledAt());
    }

    /** Empty when nothing is saved or the stored secrets cannot be read. */
    public Optional<Mailbox> mailbox(long businessId) {
        return row(businessId).flatMap(r -> {
            try {
                return Optional.of(new Mailbox(businessId, r.provider(), r.fromAddress(), r.fromName(), r.signature(),
                        r.sa() == null ? null : cipher.decrypt(r.sa()), r.smtpHost(), r.smtpPort() == null ? 465 : r.smtpPort(),
                        r.imapHost(), r.imapPort() == null ? 993 : r.imapPort(),
                        r.password() == null ? null : cipher.decrypt(r.password()), r.sendingEnabled(), r.dailyLimit()));
            } catch (IllegalStateException e) {
                return Optional.empty();
            }
        });
    }

    public List<Long> configuredBusinesses() {
        return jdbc.queryForList("SELECT business_id FROM email_connection ORDER BY business_id", Long.class);
    }

    public Settings save(long businessId, Update u) {
        if (!cipher.isConfigured()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Credential encryption is not configured on the server");
        }
        Settings old = get(businessId);
        Mailbox.Provider provider = u.provider() != null ? u.provider() : old.provider();
        String from = u.fromAddress() == null ? old.fromAddress() : EmailAddresses.normalize(u.fromAddress());
        if (from != null && !EmailAddresses.isSyntaxValid(from)) throw bad("The business address is not a valid email");
        String fromName = u.fromName() == null ? old.fromName() : singleLine(u.fromName());
        String signature = u.signature() == null ? old.signature() : blankToNull(u.signature().replace("\r\n", "\n"));
        String sa = blankToNull(u.serviceAccountJson());
        if (sa != null) requireServiceAccount(sa);
        String password = blankToNull(u.password());
        String smtpHost = u.smtpHost() == null ? old.smtpHost() : blankToNull(u.smtpHost());
        String imapHost = u.imapHost() == null ? old.imapHost() : blankToNull(u.imapHost());
        Integer smtpPort = port(u.smtpPort() == null ? old.smtpPort() : u.smtpPort());
        Integer imapPort = port(u.imapPort() == null ? old.imapPort() : u.imapPort());
        int limit = u.dailyLimit() == null ? old.dailyLimit() : u.dailyLimit();
        if (limit < 1 || limit > 500) throw bad("The daily limit must be between 1 and 500");
        boolean enabled = u.sendingEnabled() == null ? old.sendingEnabled() : u.sendingEnabled();
        boolean hasSecret = provider == Mailbox.Provider.GMAIL
                ? sa != null || old.serviceAccountEmail() != null
                : smtpHost != null && (password != null || old.passwordSaved());
        if (enabled && (from == null || !hasSecret)) {
            throw bad("Save the business address and the mailbox credentials before turning sending on");
        }
        jdbc.update("""
                INSERT INTO email_connection (business_id, provider, from_address, from_name, signature,
                    gmail_service_account_encrypted, mail_password_encrypted, smtp_host, smtp_port, imap_host, imap_port,
                    sending_enabled, daily_limit)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (business_id) DO UPDATE SET provider = EXCLUDED.provider, from_address = EXCLUDED.from_address,
                    from_name = EXCLUDED.from_name, signature = EXCLUDED.signature,
                    gmail_service_account_encrypted = COALESCE(EXCLUDED.gmail_service_account_encrypted, email_connection.gmail_service_account_encrypted),
                    mail_password_encrypted = COALESCE(EXCLUDED.mail_password_encrypted, email_connection.mail_password_encrypted),
                    smtp_host = EXCLUDED.smtp_host, smtp_port = EXCLUDED.smtp_port, imap_host = EXCLUDED.imap_host,
                    imap_port = EXCLUDED.imap_port, sending_enabled = EXCLUDED.sending_enabled,
                    daily_limit = EXCLUDED.daily_limit, updated_at = now()
                """, businessId, provider.name(), from, fromName, signature,
                sa == null ? null : cipher.encrypt(sa), password == null ? null : cipher.encrypt(password),
                smtpHost, smtpPort, imapHost, imapPort, enabled, limit);
        return get(businessId);
    }

    /** Signs in to the mail server both ways. Sends nothing. */
    public CheckResult check(long businessId) {
        Mailbox box = mailbox(businessId).orElse(null);
        if (box == null) return new CheckResult(false, "Nothing is saved yet", false, "Nothing is saved yet");
        String sendError = null;
        String receiveError = null;
        if (!box.canSend()) sendError = "The business address or credentials are missing";
        else {
            try {
                gateway.checkSend(box);
            } catch (Exception e) {
                sendError = describe(e, box);
            }
        }
        if (!box.canReceive()) receiveError = "The business address or the receiving server is missing";
        else {
            try {
                gateway.checkReceive(box);
            } catch (Exception e) {
                receiveError = describe(e, box);
            }
        }
        jdbc.update("UPDATE email_connection SET last_checked_at = now(), send_error = ?, receive_error = ? WHERE business_id = ?",
                sendError, receiveError, businessId);
        return new CheckResult(sendError == null, sendError == null ? "Sign in works" : sendError,
                receiveError == null, receiveError == null ? "Replies can be read" : receiveError);
    }

    /** A short reason fit for the screen; never contains the password. */
    static String describe(Exception e, Mailbox box) {
        String message = e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
        if (box.password() != null) message = message.replace(box.password(), "••••");
        message = message.replaceAll("\\s+", " ").strip();
        return message.length() > 300 ? message.substring(0, 300) : message;
    }

    private void requireServiceAccount(String value) {
        try {
            JsonNode sa = json.readTree(value);
            if (sa.path("client_email").asText().isBlank() || sa.path("private_key").asText().isBlank()) {
                throw bad("This is not a service account key: client_email or private_key is missing");
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw bad("The service account key is not valid JSON");
        }
    }

    private static Integer port(Integer p) {
        if (p != null && (p < 1 || p > 65535)) throw bad("The port is out of range");
        return p;
    }

    private static String singleLine(String s) {
        return blankToNull(s.replaceAll("[\\r\\n]+", " "));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
