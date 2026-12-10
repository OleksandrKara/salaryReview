package com.salonreview.attachment;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Email files in the shared attachment table ({@code sms_message_media}, see
 * {@link com.salonreview.domain.MessageAttachment}). Every read of file bytes is scoped to one business.
 */
@Component
public class AttachmentStore {

    /** A file without its bytes, for lists. */
    public record Meta(long id, String name, String contentType, long size, boolean dangerous) {
    }

    private final JdbcTemplate jdbc;

    public AttachmentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void addToEmail(long emailMessageId, AttachmentFile file) {
        // The token column is required and unique; it never opens an email file (the public endpoint serves MMS only).
        jdbc.update("INSERT INTO sms_message_media (email_message_id, content_type, file_data, access_token, file_name, size_bytes) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", emailMessageId, file.contentType(), file.data(),
                "e-" + UUID.randomUUID(), file.name(), (long) file.data().length);
    }

    public Map<Long, List<Meta>> ofEmails(Collection<Long> emailMessageIds) {
        Map<Long, List<Meta>> result = new LinkedHashMap<>();
        if (emailMessageIds.isEmpty()) return result;
        jdbc.query("SELECT id, email_message_id, file_name, content_type, size_bytes FROM sms_message_media "
                        + "WHERE email_message_id = ANY(?::bigint[]) ORDER BY id",
                rs -> {
                    String name = rs.getString("file_name");
                    result.computeIfAbsent(rs.getLong("email_message_id"), k -> new ArrayList<>()).add(new Meta(rs.getLong("id"),
                            name, rs.getString("content_type"), rs.getLong("size_bytes"), AttachmentPolicy.isDangerous(name)));
                }, (Object) emailMessageIds.toArray(new Long[0]));
        return result;
    }

    /** The bytes of one email file, only if it belongs to this business. */
    public Optional<AttachmentFile> open(long businessId, long attachmentId) {
        return jdbc.query("SELECT a.file_name, a.content_type, a.file_data FROM sms_message_media a "
                        + "JOIN email_message e ON e.id = a.email_message_id WHERE a.id = ? AND e.business_id = ?",
                (rs, i) -> new AttachmentFile(rs.getString(1), rs.getString(2), rs.getBytes(3)), attachmentId, businessId)
                .stream().findFirst();
    }

    /** Which email a file belongs to, within one business. */
    public Optional<Long> emailOf(long businessId, long attachmentId) {
        return jdbc.queryForList("SELECT e.id FROM sms_message_media a JOIN email_message e ON e.id = a.email_message_id "
                + "WHERE a.id = ? AND e.business_id = ?", Long.class, attachmentId, businessId).stream().findFirst();
    }
}
