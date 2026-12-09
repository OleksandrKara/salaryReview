package com.salonreview.email;

import com.salonreview.sms.SmsEventBroadcaster;
import com.salonreview.telegram.TelegramNotificationService;
import com.salonreview.util.PhoneNumbers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Brings client replies into the Messages inbox. A message is stored only when it answers one of ours, comes from an
 * address we wrote to, or from a known client; the rest of the mailbox is none of this app's business.
 */
@Service
public class EmailInboxService {

    private static final Logger log = LoggerFactory.getLogger(EmailInboxService.class);
    private static final Pattern ID = Pattern.compile("<[^<>\\s]+>");
    private static final Pattern OPT_OUT = Pattern.compile("(?i)^\\s*(stop|unsubscribe|remove me)[\\s.!]*(\\n|$)");
    /** Re-read a little of the past on every run so a message that arrived mid-poll is not lost. */
    private static final Duration OVERLAP = Duration.ofMinutes(15);

    /** A mailbox that refused us (IMAP off, scope missing) is left alone for a while: repeated failed sign-ins get accounts locked. */
    private static final Duration RETRY_AFTER_FAILURE = Duration.ofMinutes(30);

    private final java.util.Map<Long, Instant> retryAt = new java.util.concurrent.ConcurrentHashMap<>();
    private final EmailConnectionService connections;
    private final EmailStore store;
    private final EmailDirectory directory;
    private final MailGateway gateway;
    private final SmsEventBroadcaster events;
    private final TelegramNotificationService telegram;
    private final JdbcTemplate jdbc;
    private final String publicBaseUrl;

    public EmailInboxService(EmailConnectionService connections, EmailStore store, EmailDirectory directory,
                             MailGateway gateway, SmsEventBroadcaster events, TelegramNotificationService telegram,
                             JdbcTemplate jdbc, @Value("${app.public-base-url}") String publicBaseUrl) {
        this.connections = connections;
        this.store = store;
        this.directory = directory;
        this.gateway = gateway;
        this.events = events;
        this.telegram = telegram;
        this.jdbc = jdbc;
        this.publicBaseUrl = publicBaseUrl;
    }

    public void pollAll() {
        for (long businessId : connections.configuredBusinesses()) {
            try {
                poll(businessId);
                alert(businessId);
            } catch (RuntimeException e) {
                log.warn("Email poll of business {} failed: {}", businessId, e.toString());
            }
        }
    }

    /** Reads the mailbox once email is in use for the business: sending is on, or we wrote to someone lately. */
    void poll(long businessId) {
        Mailbox box = connections.mailbox(businessId).orElse(null);
        if (box == null || !box.canReceive()) return;
        Boolean inUse = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM email_message WHERE business_id = ? AND direction = 'OUT' "
                + "AND created_at > now() - interval '90 days')", Boolean.class, businessId);
        if (!box.sendingEnabled() && !Boolean.TRUE.equals(inUse)) return;
        if (Instant.now().isBefore(retryAt.getOrDefault(businessId, Instant.EPOCH))) return;
        Timestamp last = jdbc.queryForObject("SELECT last_polled_at FROM email_connection WHERE business_id = ?",
                Timestamp.class, businessId);
        Instant started = Instant.now();
        // The first run starts from now: old mail in the box is not pulled into the inbox.
        Instant since = (last == null ? started : last.toInstant()).minus(OVERLAP);
        try {
            gateway.receive(box, since, message -> ingest(box, message));
            jdbc.update("UPDATE email_connection SET last_polled_at = ?, receive_error = NULL WHERE business_id = ?",
                    Timestamp.from(started), businessId);
        } catch (Exception e) {
            retryAt.put(businessId, started.plus(RETRY_AFTER_FAILURE));
            jdbc.update("UPDATE email_connection SET receive_error = ? WHERE business_id = ?",
                    EmailConnectionService.describe(e, box), businessId);
        }
    }

    /** Stores one received message if it is a client's; safe to call again with the same message. */
    boolean ingest(Mailbox box, MailMessages.Incoming m) {
        long businessId = box.businessId();
        if (m.from() == null || m.from().equals(box.fromAddress())) return false;
        if (m.from().startsWith("mailer-daemon@") || m.from().startsWith("postmaster@")) {
            bounced(businessId, m);
            return false;
        }
        String messageId = m.messageId() != null ? m.messageId()
                : "<no-id-" + Integer.toHexString((m.from() + m.subject() + m.sentAt()).hashCode()) + "@inbound>";
        String key = threadOf(businessId, m).orElse(null);
        if (key == null) return false;
        String phone = PhoneNumbers.isEmailKey(key) ? null : key;
        // Automatic replies are shown but never counted as unread or announced.
        int added = jdbc.update("""
                INSERT INTO email_message (business_id, direction, from_address, to_address, subject, body_text, message_id,
                    in_reply_to, "references", thread_key, phone_number, status, read_at, telegram_alerted_at, created_at)
                VALUES (?, 'IN', ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED', ?, ?, ?)
                ON CONFLICT (business_id, message_id) WHERE direction = 'IN' DO NOTHING
                """, businessId, m.from(), box.fromAddress(), m.subject(), m.body(), messageId, m.inReplyTo(), m.references(),
                key, phone, m.automatic() ? Timestamp.from(Instant.now()) : null,
                m.automatic() ? Timestamp.from(Instant.now()) : null, Timestamp.from(Instant.now()));
        if (added == 0) return false;
        if (OPT_OUT.matcher(m.body()).find()) store.suppress(businessId, m.from(), "the client asked to stop");
        events.broadcast(key);
        return true;
    }

    private Optional<String> threadOf(long businessId, MailMessages.Incoming m) {
        String[] ids = referencedIds(m.inReplyTo(), m.references()).toArray(new String[0]);
        if (ids.length > 0) {
            List<String> answered = jdbc.queryForList("SELECT thread_key FROM email_message WHERE business_id = ? "
                            + "AND direction = 'OUT' AND message_id = ANY(?::text[]) ORDER BY created_at DESC LIMIT 1",
                    String.class, businessId, (Object) ids);
            if (!answered.isEmpty()) return Optional.of(answered.get(0));
        }
        List<String> written = jdbc.queryForList("SELECT thread_key FROM email_message WHERE business_id = ? AND direction = 'OUT' "
                + "AND lower(to_address) = ? ORDER BY created_at DESC LIMIT 1", String.class, businessId, m.from());
        if (!written.isEmpty()) return Optional.of(written.get(0));
        return directory.byAddress(businessId, m.from())
                .map(p -> p.phone() != null ? p.phone() : PhoneNumbers.EMAIL_PREFIX + m.from());
    }

    private static List<String> referencedIds(String... headers) {
        List<String> ids = new ArrayList<>();
        for (String h : headers) {
            if (h == null) continue;
            Matcher matcher = ID.matcher(h);
            while (matcher.find()) ids.add(matcher.group());
        }
        return ids;
    }

    /** A delivery failure notice about one of ours: mark it failed and stop writing to that address. */
    private void bounced(long businessId, MailMessages.Incoming m) {
        if (!m.raw().matches("(?is).*(Action:\\s*failed|Status:\\s*5\\.\\d+\\.\\d+|Address not found|Undeliverable).*")) return;
        String[] ids = referencedIds(m.raw()).toArray(new String[0]);
        if (ids.length == 0) return;
        jdbc.query("""
                UPDATE email_message SET status = 'FAILED', error = 'Bounced: the address did not accept the message'
                WHERE business_id = ? AND direction = 'OUT' AND status = 'SENT' AND message_id = ANY(?::text[])
                RETURNING to_address, thread_key
                """, rs -> {
            store.suppress(businessId, rs.getString(1), "an earlier email bounced");
            events.broadcast(rs.getString(2));
        }, businessId, (Object) ids);
    }

    private record Pending(long id, String key, String from, String subject, String body) {
    }

    /** Tells the team about new replies, retrying for a day until Telegram confirms. */
    void alert(long businessId) {
        List<Pending> pending = jdbc.query("SELECT id, thread_key, from_address, subject, body_text FROM email_message "
                        + "WHERE business_id = ? AND direction = 'IN' AND telegram_alerted_at IS NULL "
                        + "AND created_at > now() - interval '24 hours' ORDER BY id LIMIT 20",
                (rs, i) -> new Pending(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
                businessId);
        for (Pending p : pending) {
            String name = directory.byAddress(businessId, p.from()).map(EmailDirectory.Person::name).orElse(null);
            String snippet = p.body().length() > 600 ? p.body().substring(0, 600) + "…" : p.body();
            String text = "📧 New email from " + (name == null ? p.from() : name + " (" + p.from() + ")")
                    + "\nSubject: " + p.subject() + "\n\n" + snippet + "\n\nOpen: " + publicBaseUrl
                    + "/admin/messages?phone=" + URLEncoder.encode(p.key(), StandardCharsets.UTF_8) + "&business=" + businessId;
            if (telegram.sendPlainText(businessId, text)) {
                jdbc.update("UPDATE email_message SET telegram_alerted_at = now() WHERE id = ?", p.id());
            }
        }
    }
}
