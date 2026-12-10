package com.salonreview.email;

import com.salonreview.util.PhoneNumbers;
import com.salonreview.attachment.AttachmentStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Reads and read-state of {@code email_message}, plus the opt-out list. Every query is scoped to one business. */
@Component
public class EmailStore {

    public record Email(long id, String direction, String from, String to, String subject, String body, String status,
                        String error, Instant at, Instant readAt, String messageId, String references, String threadKey,
                        String templateKey, String quoted, boolean hasHtml, List<AttachmentStore.Meta> attachments) {
    }

    private static final RowMapper<Email> MAPPER = (rs, i) -> new Email(rs.getLong("id"), rs.getString("direction"),
            rs.getString("from_address"), rs.getString("to_address"), rs.getString("subject"), rs.getString("body_text"),
            rs.getString("status"), rs.getString("error"), rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("read_at") == null ? null : rs.getTimestamp("read_at").toInstant(),
            rs.getString("message_id"), rs.getString("references"), rs.getString("thread_key"),
            rs.getString("template_key"), rs.getString("quoted_text"), rs.getString("html_body") != null, List.of());

    private final JdbcTemplate jdbc;
    private final AttachmentStore attachments;

    public EmailStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.attachments = new AttachmentStore(jdbc);
    }

    public List<Email> thread(long businessId, String key) {
        return withAttachments(jdbc.query("SELECT * FROM email_message WHERE business_id = ? AND thread_key = ? ORDER BY created_at, id",
                MAPPER, businessId, key));
    }

    private List<Email> withAttachments(List<Email> emails) {
        var files = attachments.ofEmails(emails.stream().map(Email::id).toList());
        return emails.stream().map(e -> !files.containsKey(e.id()) ? e : new Email(e.id(), e.direction(), e.from(), e.to(),
                e.subject(), e.body(), e.status(), e.error(), e.at(), e.readAt(), e.messageId(), e.references(), e.threadKey(),
                e.templateKey(), e.quoted(), e.hasHtml(), files.get(e.id()))).toList();
    }

    /** Emails of one client for the CRM card: by phone conversation or by any of their addresses. */
    public List<Email> forPerson(long businessId, String phone, List<String> addresses) {
        String key = PhoneNumbers.last10Digits(phone).isEmpty() ? "" : PhoneNumbers.normalize(phone);
        String[] mails = addresses.toArray(new String[0]);
        return withAttachments(jdbc.query("""
                SELECT * FROM email_message WHERE business_id = ? AND (thread_key = ?
                    OR lower(CASE WHEN direction = 'IN' THEN from_address ELSE to_address END) = ANY(?::text[]))
                ORDER BY created_at DESC LIMIT 100
                """, MAPPER, businessId, key, mails));
    }

    public Optional<String> html(long businessId, String key, long id) {
        return jdbc.queryForList("SELECT html_body FROM email_message WHERE business_id = ? AND thread_key = ? AND id = ? "
                + "AND html_body IS NOT NULL", String.class, businessId, key, id).stream().findFirst();
    }

    public Optional<Email> latest(long businessId, String key) {
        return jdbc.query("SELECT * FROM email_message WHERE business_id = ? AND thread_key = ? AND status IN ('SENT', 'RECEIVED') "
                + "ORDER BY created_at DESC, id DESC LIMIT 1", MAPPER, businessId, key).stream().findFirst();
    }

    public long unreadCount(long businessId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM email_message WHERE business_id = ? AND direction = 'IN' AND read_at IS NULL",
                Long.class, businessId);
        return n == null ? 0 : n;
    }

    public int markThreadRead(long businessId, String key, Instant graceStart) {
        return jdbc.update("UPDATE email_message SET read_at = now() WHERE business_id = ? AND thread_key = ? AND direction = 'IN' "
                        + "AND read_at IS NULL AND (manual_unread_at IS NULL OR manual_unread_at < ?)",
                businessId, key, Timestamp.from(graceStart));
    }

    public Optional<Instant> latestInboundAt(long businessId, String key) {
        return jdbc.query("SELECT max(created_at) FROM email_message WHERE business_id = ? AND thread_key = ? AND direction = 'IN'",
                (rs, i) -> rs.getTimestamp(1), businessId, key).stream().filter(java.util.Objects::nonNull)
                .map(Timestamp::toInstant).findFirst();
    }

    public void markLastInboundUnread(long businessId, String key) {
        jdbc.update("UPDATE email_message SET read_at = NULL, manual_unread_at = now() WHERE id = (SELECT id FROM email_message "
                + "WHERE business_id = ? AND thread_key = ? AND direction = 'IN' ORDER BY created_at DESC, id DESC LIMIT 1)",
                businessId, key);
    }

    public record SearchHit(String key, String snippet, String direction, Instant at) {
    }

    /** Newest first: subject, body or either address contains the text. */
    public List<SearchHit> search(long businessId, String q) {
        String like = "%" + q.toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        return jdbc.query("""
                SELECT thread_key, subject, direction, created_at FROM email_message
                WHERE business_id = ? AND (lower(subject) LIKE ? OR lower(body_text) LIKE ?
                    OR lower(from_address) LIKE ? OR lower(to_address) LIKE ?)
                ORDER BY created_at DESC LIMIT 200
                """, (rs, i) -> new SearchHit(rs.getString("thread_key"), rs.getString("subject"),
                "IN".equals(rs.getString("direction")) ? "INBOUND" : "OUTBOUND", rs.getTimestamp("created_at").toInstant()),
                businessId, like, like, like, like);
    }

    public Optional<String> suppression(long businessId, String address) {
        return jdbc.queryForList("SELECT reason FROM email_suppression WHERE business_id = ? AND email_address = ?",
                String.class, businessId, address).stream().findFirst();
    }

    public void suppress(long businessId, String address, String reason) {
        jdbc.update("INSERT INTO email_suppression (business_id, email_address, reason) VALUES (?, ?, ?) "
                + "ON CONFLICT (business_id, email_address) DO NOTHING", businessId, address, reason);
    }

    public void unsuppress(long businessId, String address) {
        jdbc.update("DELETE FROM email_suppression WHERE business_id = ? AND email_address = ?", businessId, address);
    }

    public List<String> suppressedAmong(long businessId, List<String> addresses) {
        return jdbc.queryForList("SELECT email_address FROM email_suppression WHERE business_id = ? AND email_address = ANY(?::text[])",
                String.class, businessId, (Object) addresses.toArray(new String[0]));
    }
}
