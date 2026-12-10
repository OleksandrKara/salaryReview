package com.salonreview.email;

import com.salonreview.attachment.AttachmentFile;
import com.salonreview.attachment.AttachmentPolicy;
import jakarta.activation.DataHandler;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimePart;
import jakarta.mail.util.ByteArrayDataSource;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;

/** Building and reading RFC 822 messages, shared by the Gmail API and SMTP/IMAP routes. */
public final class MailMessages {

    private static final int MAX_BODY = 20_000;
    private static final int MAX_QUOTED = 20_000;
    private static final int MAX_HTML = 500_000;
    /** Inline pictures smaller than this are tracking pixels and social icons. */
    private static final int MIN_INLINE_IMAGE = 3 * 1024;
    /** Only bounce notices are searched as raw text, and they are small. */
    private static final int MAX_RAW = 200_000;

    private MailMessages() {
    }

    public record Outgoing(String fromAddress, String fromName, String to, String subject, String body,
                           String messageId, String inReplyTo, String references, String html, List<AttachmentFile> files) {
        public Outgoing(String fromAddress, String fromName, String to, String subject, String body, String messageId,
                        String inReplyTo, String references) {
            this(fromAddress, fromName, to, subject, body, messageId, inReplyTo, references, null, List.of());
        }
    }

    /**
     * A received message reduced to what the inbox needs: {@code body} is the new text, {@code quoted} what was cut from
     * under it, {@code html} the sanitized original design (null for a plain letter).
     */
    public record Incoming(String from, String to, String subject, String body, String messageId, String inReplyTo,
                           String references, boolean automatic, Instant sentAt, String raw, String quoted, String html,
                           List<AttachmentFile> files) {
    }

    /** A message that keeps our own Message-ID instead of letting the library generate one. */
    private static final class FixedIdMessage extends MimeMessage {
        private final String id;

        FixedIdMessage(Session session, String id) {
            super(session);
            this.id = id;
        }

        @Override
        protected void updateMessageID() throws MessagingException {
            setHeader("Message-ID", id);
        }
    }

    static MimeMessage build(Session session, Outgoing m) throws MessagingException, IOException {
        MimeMessage mime = new FixedIdMessage(session, m.messageId());
        InternetAddress from = new InternetAddress(m.fromAddress(), m.fromName(), "UTF-8");
        mime.setFrom(from);
        mime.setReplyTo(new InternetAddress[]{new InternetAddress(m.fromAddress(), m.fromName(), "UTF-8")});
        mime.setRecipient(Message.RecipientType.TO, new InternetAddress(m.to(), true));
        mime.setSubject(m.subject(), "UTF-8");
        mime.setSentDate(new Date());
        if (m.inReplyTo() != null) mime.setHeader("In-Reply-To", m.inReplyTo());
        if (m.references() != null) mime.setHeader("References", MimeUtility.fold(12, m.references()));
        if (m.files() == null || m.files().isEmpty()) {
            if (m.html() == null) mime.setText(m.body(), "UTF-8");
            else mime.setContent(alternative(m.body(), m.html()));
        } else {
            MimeMultipart mixed = new MimeMultipart("mixed");
            MimeBodyPart letter = new MimeBodyPart();
            if (m.html() == null) letter.setText(m.body(), "UTF-8");
            else letter.setContent(alternative(m.body(), m.html()));
            mixed.addBodyPart(letter);
            for (AttachmentFile file : m.files()) {
                MimeBodyPart part = new MimeBodyPart();
                part.setDataHandler(new DataHandler(new ByteArrayDataSource(file.data(), file.contentType())));
                part.setDisposition(Part.ATTACHMENT);
                part.setFileName(file.name());
                part.setHeader("Content-Transfer-Encoding", "base64");
                mixed.addBodyPart(part);
            }
            mime.setContent(mixed);
        }
        mime.saveChanges();
        return mime;
    }

    static Incoming parse(byte[] rfc822) throws MessagingException, IOException {
        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(rfc822));
        return parse(mime, new String(rfc822, StandardCharsets.ISO_8859_1));
    }

    static Incoming parse(MimeMessage mime, String raw) throws MessagingException, IOException {
        String auto = mime.getHeader("Auto-Submitted", null);
        String precedence = mime.getHeader("Precedence", null);
        boolean automatic = (auto != null && !auto.equalsIgnoreCase("no"))
                || (precedence != null && precedence.matches("(?i)\\s*(bulk|junk|list|auto_reply)\\s*"))
                || mime.getHeader("X-Autoreply", null) != null;
        Found found = new Found();
        collect(mime, found, 0);
        String quoted = "";
        String body;
        if (found.plain != null) {
            ReplyText split = ReplyText.split(found.plain);
            body = split.reply();
            quoted = split.quoted();
        } else if (found.html != null) {
            // The history of an HTML letter sits in its own blocks; cut those first, then look for text markers.
            Document doc = Jsoup.parse(found.html);
            var history = doc.select("blockquote, .gmail_quote, #divRplyFwdMsg, #appendonsend ~ *");
            String old = history.stream().filter(e -> e.parents().stream().noneMatch(history::contains))
                    .map(e -> htmlToText(e.outerHtml())).collect(Collectors.joining("\n")).strip();
            history.remove();
            ReplyText split = ReplyText.split(htmlToText(doc.outerHtml()));
            body = split.reply();
            quoted = (split.quoted() + "\n" + old).strip();
        } else {
            body = "";
        }
        for (String name : found.skipped) {
            body += (body.isEmpty() ? "" : "\n") + "[Attachment not saved, open it in the mailbox: " + name + "]";
        }
        Date date = mime.getSentDate();
        return new Incoming(address(mime.getFrom()), address(mime.getRecipients(Message.RecipientType.TO)),
                mime.getSubject() == null ? "" : mime.getSubject().strip(), limit(body, MAX_BODY),
                trim(mime.getHeader("Message-ID", null)), trim(mime.getHeader("In-Reply-To", null)),
                trim(mime.getHeader("References", " ")), automatic, date == null ? null : date.toInstant(),
                raw.length() > MAX_RAW ? raw.substring(0, MAX_RAW) : raw,
                quoted.isEmpty() ? null : limit(quoted, MAX_QUOTED), sanitize(found.html), List.copyOf(found.files));
    }

    private static String limit(String text, int max) {
        String clean = text.replace("\u0000", "");
        return clean.length() > max ? clean.substring(0, max) + "…" : clean;
    }

    private static String trim(String header) {
        return header == null ? null : header.replaceAll("\\s+", " ").trim();
    }

    private static String address(jakarta.mail.Address[] list) {
        if (list == null || list.length == 0 || !(list[0] instanceof InternetAddress a)) return null;
        return EmailAddresses.normalize(a.getAddress());
    }

    private static final class Found {
        private String plain;
        private String html;
        private final List<AttachmentFile> files = new ArrayList<>();
        private final List<String> skipped = new ArrayList<>();
        private long bytes;
    }

    private static void collect(Part part, Found found, int depth) throws MessagingException, IOException {
        if (depth > 8) return;
        if (part.isMimeType("multipart/*")) {
            Multipart mp = (Multipart) part.getContent();
            for (int i = 0; i < mp.getCount(); i++) collect(mp.getBodyPart(i), found, depth + 1);
            return;
        }
        boolean attached = Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition());
        String name = fileName(part);
        if (!attached && name == null && part.isMimeType("text/plain")) {
            // Mail apps split one letter around inline pictures.
            found.plain = (found.plain == null ? "" : found.plain + "\n") + content(part);
            return;
        }
        if (!attached && part.isMimeType("text/html") && (name == null || found.html == null)) {
            if (found.html == null) found.html = content(part);
            return;
        }
        if (part.isMimeType("application/pgp-signature") || part.isMimeType("application/pkcs7-signature")
                || part.isMimeType("application/x-pkcs7-signature")) {
            return;
        }
        String type = part.getContentType() == null ? null : part.getContentType().split(";", 2)[0].trim().toLowerCase();
        if (name == null) name = defaultName(type);
        name = AttachmentPolicy.cleanName(name);
        if (found.files.size() >= AttachmentPolicy.MAX_INBOUND_FILES) {
            found.skipped.add(name);
            return;
        }
        byte[] data;
        try (InputStream in = part.getInputStream()) {
            data = in.readNBytes((int) AttachmentPolicy.MAX_INBOUND_FILE_BYTES + 1);
        }
        if (data.length > AttachmentPolicy.MAX_INBOUND_FILE_BYTES
                || found.bytes + data.length > AttachmentPolicy.MAX_INBOUND_TOTAL_BYTES) {
            found.skipped.add(name);
            return;
        }
        if (!attached && part instanceof MimePart m && m.getContentID() != null && part.isMimeType("image/*")
                && data.length < MIN_INLINE_IMAGE) {
            return;
        }
        if (data.length == 0) return;
        found.bytes += data.length;
        found.files.add(new AttachmentFile(name, AttachmentPolicy.contentType(type, name), data));
    }

    private static String content(Part part) throws MessagingException, IOException {
        try {
            return String.valueOf(part.getContent());
        } catch (UnsupportedEncodingException e) {
            // A made-up charset name: read the bytes as UTF-8 rather than lose the letter.
            try (InputStream in = part.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    private static String fileName(Part part) throws MessagingException {
        try {
            String name = part.getFileName();
            return name == null ? null : MimeUtility.decodeText(name);
        } catch (UnsupportedEncodingException e) {
            return "file";
        }
    }

    private static String defaultName(String type) {
        if (type == null) return "file";
        if (type.equals("text/calendar")) return "invite.ics";
        if (type.equals("message/rfc822")) return "email.eml";
        String sub = type.substring(type.indexOf('/') + 1).replaceAll("[^a-z0-9]", "");
        return (type.startsWith("image/") ? "image." : "file.") + (sub.equals("jpeg") ? "jpg" : sub);
    }

    private static String htmlToText(String html) {
        Document doc = Jsoup.parse(html);
        doc.select("style, script, head, title").remove();
        // Keep where a link points when its text does not say.
        for (Element a : doc.select("a[href^=http]")) {
            String href = a.attr("href");
            if (href.length() <= 200 && !a.text().contains(href.replaceFirst("^https?://(www\\.)?", "").replaceFirst("/$", ""))) {
                a.appendText(" (" + href + ")");
            }
        }
        doc.select("br").append("\\n");
        doc.select("p, div, li, tr, h1, h2, h3, h4, blockquote").append("\\n");
        return doc.text().replace("\\n", "\n").replaceAll("[ \\t\\x0B\\u00A0]*\\n[ \\t\\x0B\\u00A0]*", "\n").replaceAll("\\n{3,}", "\n\n").strip();
    }

    /**
     * The original design for "View original": no scripts, forms or frames, and a policy that stops the browser
     * fetching anything from outside (which would tell the sender the letter was opened).
     */
    static String sanitize(String html) {
        if (html == null || html.length() > MAX_HTML) return null;
        Document doc = Jsoup.parse(html);
        doc.select("script, iframe, frame, frameset, object, embed, applet, form, input, button, textarea, select, meta, "
                + "base, link, svg, math, noscript, template").remove();
        for (Element e : doc.getAllElements()) {
            for (var attribute : e.attributes().asList()) {
                String key = attribute.getKey().toLowerCase();
                if (key.startsWith("on") || key.equals("href") || key.equals("action") || key.equals("formaction")
                        || key.equals("srcdoc") || key.equals("ping")) {
                    e.removeAttr(attribute.getKey());
                }
            }
        }
        doc.head().prepend("<meta charset=\"utf-8\"><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; "
                + "img-src data:; style-src 'unsafe-inline'\">");
        return doc.outerHtml().replace("\u0000", "");
    }

    /** The new part of a reply; the whole text if nothing would be left. */
    static String stripQuoted(String body) {
        return ReplyText.split(body).reply();
    }

    private static MimeMultipart alternative(String text, String html) throws MessagingException {
        // Plain text first: mail apps show the last alternative they can render.
        MimeMultipart alternative = new MimeMultipart("alternative");
        MimeBodyPart plain = new MimeBodyPart();
        plain.setText(text, "UTF-8");
        MimeBodyPart rich = new MimeBodyPart();
        rich.setText(html, "UTF-8", "html");
        alternative.addBodyPart(plain);
        alternative.addBodyPart(rich);
        return alternative;
    }
}
