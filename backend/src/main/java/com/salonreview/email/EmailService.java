package com.salonreview.email;

import com.salonreview.attachment.AttachmentFile;
import com.salonreview.attachment.AttachmentPolicy;
import com.salonreview.attachment.AttachmentStore;
import com.salonreview.repo.BlockedNumberRepository;
import com.salonreview.sms.SmsEventBroadcaster;
import com.salonreview.util.PhoneNumbers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** A manager's email to a client: the guards, the log row and the hand-off to the mail server. */
@Service
public class EmailService {

    private static final Logger log = LoggerFactory.getLogger(EmailService.class);
    private static final ZoneId SALON = ZoneId.of("America/Los_Angeles");
    private static final Pattern REPLY_PREFIX = Pattern.compile("(?i)^\\s*((re|fwd?|aw)\\s*:\\s*)+");

    public record Composer(boolean enabled, String from, String fromName, String to, String signature, String subject,
                           String blockedReason, int sentToday, int dailyLimit, List<EmailTemplateService.Option> templates) {
    }

    /** Either free text in {@code body}, or a {@code template} with the values the manager typed in {@code fields}. */
    public record SendRequest(String to, String subject, String body, String template, Map<String, String> fields) {
        public SendRequest(String to, String subject, String body) {
            this(to, subject, body, null, null);
        }
    }

    public record PreviewRequest(String to, String template, Map<String, String> fields) {
    }

    public record SendResult(boolean sent, String error, Long id) {
    }

    private final EmailConnectionService connections;
    private final EmailStore store;
    private final EmailDirectory directory;
    private final MailGateway gateway;
    private final BlockedNumberRepository blockedNumbers;
    private final SmsEventBroadcaster events;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EmailTemplateService templates;

    public EmailService(EmailConnectionService connections, EmailStore store, EmailDirectory directory, MailGateway gateway,
                        BlockedNumberRepository blockedNumbers, SmsEventBroadcaster events, JdbcTemplate jdbc,
                        PlatformTransactionManager transactions, EmailTemplateService templates) {
        this.connections = connections;
        this.store = store;
        this.directory = directory;
        this.gateway = gateway;
        this.blockedNumbers = blockedNumbers;
        this.events = events;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.templates = templates;
    }

    /** A conversation key is a phone number or {@code email:<address>}. */
    public static String requireKey(String raw) {
        String key = PhoneNumbers.normalize(raw);
        boolean ok = PhoneNumbers.isEmailKey(key)
                ? EmailAddresses.isSyntaxValid(key.substring(PhoneNumbers.EMAIL_PREFIX.length()))
                : !PhoneNumbers.last10Digits(key).isEmpty();
        if (!ok) throw bad("Unknown conversation");
        return key;
    }

    public Composer composer(long businessId, String rawKey, Long userId) {
        String key = requireKey(rawKey);
        Mailbox box = connections.mailbox(businessId).orElse(null);
        boolean enabled = box != null && box.sendingEnabled() && box.canSend();
        String to = directory.addressFor(businessId, key).orElse(null);
        String subject = store.latest(businessId, key).map(e -> reply(e.subject())).orElse("");
        return new Composer(enabled, box == null ? null : box.fromAddress(), box == null ? null : box.fromName(), to,
                box == null ? null : box.signature(), subject, to == null ? null : blockedReason(businessId, key, to),
                sentToday(businessId, userId), box == null ? 0 : box.dailyLimit(),
                templates.options(businessId));
    }

    /** The letter exactly as it would be sent, with the fields still to fill in. */
    public EmailTemplateService.Rendered preview(long businessId, String rawKey, PreviewRequest request) {
        return templates.render(businessId, requireKey(rawKey), EmailAddresses.normalize(request.to()), request.template(),
                request.fields());
    }

    /** Why this conversation or address must not be emailed, or null. */
    private String blockedReason(long businessId, String key, String to) {
        if (!PhoneNumbers.isEmailKey(key) && blockedNumbers.existsById(key)) {
            return "This client is blocked or opted out, so email is off too. Unblock the number first.";
        }
        return store.suppression(businessId, to).map(reason -> "Do not email this address: " + reason).orElse(null);
    }

    public SendResult send(long businessId, String rawKey, SendRequest request, Long userId) {
        return send(businessId, rawKey, request, List.of(), userId);
    }

    public SendResult send(long businessId, String rawKey, SendRequest request, List<AttachmentFile> attached, Long userId) {
        List<AttachmentFile> files = attached.stream().map(f -> {
            String name = AttachmentPolicy.cleanName(f.name());
            return new AttachmentFile(name, AttachmentPolicy.contentType(f.contentType(), name), f.data());
        }).toList();
        String refused = AttachmentPolicy.problem(files);
        if (refused != null) throw bad(refused);
        String key = requireKey(rawKey);
        Mailbox box = connections.mailbox(businessId).orElse(null);
        if (box == null || !box.sendingEnabled() || !box.canSend()) throw bad("Email sending is turned off for this business");
        String to = EmailAddresses.normalize(request.to());
        if (to == null) throw bad("Enter the client's email");
        String problem = EmailAddresses.problem(to);
        if (problem != null) throw bad(problem);
        if (to.equals(box.fromAddress())) throw bad("This is the business's own address");
        // An email-only conversation is the address itself, so writing to another address is another conversation.
        String threadKey = PhoneNumbers.isEmailKey(key) ? PhoneNumbers.EMAIL_PREFIX + to : key;
        String subject = request.subject() == null ? "" : request.subject().replaceAll("[\\r\\n]+", " ").strip();
        String text = request.body() == null ? "" : request.body().replace("\r\n", "\n").strip();
        String html = null;
        String templateKey = null;
        if (request.template() != null && !request.template().isBlank()) {
            EmailTemplateService.Rendered letter = templates.render(businessId, threadKey, to, request.template(), request.fields());
            if (!letter.missing().isEmpty()) throw bad("Fill in first: " + String.join(", ", letter.missing()));
            String leftover = EmailTemplateRenderer.leftover(letter.html() + " " + subject);
            if (leftover != null) throw bad("This template still contains " + leftover + " and was not sent");
            html = letter.html();
            text = letter.text();
            templateKey = letter.template();
        }
        if (subject.isEmpty()) throw bad("Subject is required");
        if (subject.length() > 200) throw bad("The subject is too long");
        if (text.isEmpty()) throw bad("Write the message first");
        if (text.length() > 20_000) throw bad("The message is too long");
        String blocked = blockedReason(businessId, threadKey, to);
        if (blocked != null) throw bad(blocked);

        EmailStore.Email parent = store.latest(businessId, threadKey)
                .filter(e -> bare(e.subject()).equalsIgnoreCase(bare(subject)) && e.messageId() != null).orElse(null);
        String inReplyTo = parent == null ? null : parent.messageId();
        String references = parent == null ? null
                : (parent.references() == null ? "" : parent.references() + " ") + parent.messageId();
        String finalSubject = parent == null ? subject : reply(subject);
        // A designed letter signs itself; the mailbox signature belongs to plain letters.
        String body = html != null || box.signature() == null ? text : text + "\n\n--\n" + box.signature();
        String htmlBody = html;
        String template = templateKey;
        String messageId = "<" + UUID.randomUUID() + "@" + box.fromAddress().substring(box.fromAddress().indexOf('@') + 1) + ">";

        // Count, duplicate check and the SENDING row happen under one lock, so two clicks or two replicas cannot both pass.
        Long id = tx.execute(status -> {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, "email-send:" + businessId);
            List<Long> same = jdbc.queryForList("SELECT id FROM email_message WHERE business_id = ? AND direction = 'OUT' "
                            + "AND lower(to_address) = ? AND subject IN (?, ?) AND body_text = ? AND status IN ('SENDING', 'SENT') "
                            + "AND created_at > now() - interval '5 minutes'", Long.class, businessId, to, bare(subject), reply(subject), body);
            // The same words with other files is a different letter.
            var sentFiles = new AttachmentStore(jdbc).ofEmails(same);
            List<String> signature = files.stream().map(f -> f.name() + ":" + f.data().length).sorted().toList();
            if (same.stream().anyMatch(i -> sentFiles.getOrDefault(i, List.of()).stream()
                    .map(m -> m.name() + ":" + m.size()).sorted().toList().equals(signature))) {
                throw bad("The same email was just sent to this address");
            }
            if (sentToday(businessId, userId) >= box.dailyLimit()) {
                throw bad("Daily limit reached: " + box.dailyLimit() + " emails per person per day");
            }
            Long row = jdbc.queryForObject("""
                    INSERT INTO email_message (business_id, direction, from_address, to_address, subject, body_text,
                        message_id, in_reply_to, "references", thread_key, phone_number, status, sent_by, created_at,
                        html_body, template_key)
                    VALUES (?, 'OUT', ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SENDING', ?, ?, ?, ?) RETURNING id
                    """, Long.class, businessId, box.fromAddress(), to, finalSubject, body, messageId, inReplyTo, references,
                    threadKey, PhoneNumbers.isEmailKey(threadKey) ? null : threadKey, userId, Timestamp.from(Instant.now()), htmlBody, template);
            AttachmentStore store = new AttachmentStore(jdbc);
            files.forEach(f -> store.addToEmail(row, f));
            return row;
        });
        try {
            String actualId = gateway.send(box, new MailMessages.Outgoing(box.fromAddress(), box.fromName(), to,
                    finalSubject, body, messageId, inReplyTo, references, htmlBody, files));
            jdbc.update("UPDATE email_message SET status = 'SENT', message_id = ? WHERE id = ?", actualId, id);
            return new SendResult(true, null, id);
        } catch (Exception e) {
            String why = EmailConnectionService.describe(e, box);
            log.warn("Email {} of business {} was not sent: {}", id, businessId, e.getClass().getSimpleName());
            jdbc.update("UPDATE email_message SET status = 'FAILED', error = ? WHERE id = ?", why, id);
            return new SendResult(false, why, id);
        } finally {
            events.broadcast(threadKey);
        }
    }

    /** Emails this person has sent today (salon days), failed ones excluded. */
    int sentToday(long businessId, Long userId) {
        Timestamp dayStart = Timestamp.from(LocalDate.now(SALON).atStartOfDay(SALON).toInstant());
        Integer n = jdbc.queryForObject("SELECT count(*) FROM email_message WHERE business_id = ? AND direction = 'OUT' "
                        + "AND sent_by IS NOT DISTINCT FROM ? AND status IN ('SENDING', 'SENT') AND created_at >= ?",
                Integer.class, businessId, userId, dayStart);
        return n == null ? 0 : n;
    }

    public List<EmailStore.Email> thread(long businessId, String key) {
        return store.thread(businessId, requireKey(key));
    }

    /** The stored design of one sent letter of this conversation. */
    public java.util.Optional<String> html(long businessId, String key, long id) {
        return store.html(businessId, requireKey(key), id);
    }

    static String bare(String subject) {
        return REPLY_PREFIX.matcher(subject).replaceFirst("").strip();
    }

    static String reply(String subject) {
        return "Re: " + bare(subject);
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
