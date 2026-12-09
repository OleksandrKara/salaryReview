package com.salonreview.email;

import jakarta.mail.BodyPart;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;

/** Building and reading RFC 822 messages, shared by the Gmail API and SMTP/IMAP routes. */
public final class MailMessages {

    private static final int MAX_BODY = 20_000;
    private static final Pattern QUOTE_HEADER = Pattern.compile(
            "(?m)^(On .{0,200}(\\n.{0,200})?wrote:\\s*$|-{3,} ?Original Message ?-{3,}|_{10,}\\s*$|From: .+\\n(Sent|Date): )");

    private MailMessages() {
    }

    public record Outgoing(String fromAddress, String fromName, String to, String subject, String body,
                           String messageId, String inReplyTo, String references, String html) {
        public Outgoing(String fromAddress, String fromName, String to, String subject, String body, String messageId,
                        String inReplyTo, String references) {
            this(fromAddress, fromName, to, subject, body, messageId, inReplyTo, references, null);
        }
    }

    /** A received message reduced to what the inbox needs. */
    public record Incoming(String from, String to, String subject, String body, String messageId, String inReplyTo,
                           String references, boolean automatic, Instant sentAt, String raw) {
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
        if (m.html() == null) {
            mime.setText(m.body(), "UTF-8");
        } else {
            // Plain text first: mail apps show the last alternative they can render.
            MimeMultipart alternative = new MimeMultipart("alternative");
            MimeBodyPart plain = new MimeBodyPart();
            plain.setText(m.body(), "UTF-8");
            MimeBodyPart rich = new MimeBodyPart();
            rich.setText(m.html(), "UTF-8", "html");
            alternative.addBodyPart(plain);
            alternative.addBodyPart(rich);
            mime.setContent(alternative);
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
        List<String> attachments = new ArrayList<>();
        String[] text = new String[2];
        collect(mime, text, attachments, 0);
        String body = text[0] != null ? text[0] : text[1] != null ? htmlToText(text[1]) : "";
        body = stripQuoted(body);
        for (String name : attachments) body += (body.isEmpty() ? "" : "\n") + "[Attachment: " + name + "]";
        if (body.length() > MAX_BODY) body = body.substring(0, MAX_BODY) + "…";
        Date date = mime.getSentDate();
        return new Incoming(address(mime.getFrom()), address(mime.getRecipients(Message.RecipientType.TO)),
                mime.getSubject() == null ? "" : mime.getSubject().strip(), body.replace("\u0000", ""),
                trim(mime.getHeader("Message-ID", null)), trim(mime.getHeader("In-Reply-To", null)),
                trim(mime.getHeader("References", " ")), automatic, date == null ? null : date.toInstant(), raw);
    }

    private static String trim(String header) {
        return header == null ? null : header.replaceAll("\\s+", " ").trim();
    }

    private static String address(jakarta.mail.Address[] list) {
        if (list == null || list.length == 0 || !(list[0] instanceof InternetAddress a)) return null;
        return EmailAddresses.normalize(a.getAddress());
    }

    private static void collect(Part part, String[] text, List<String> attachments, int depth)
            throws MessagingException, IOException {
        if (depth > 8) return;
        String disposition = part.getDisposition();
        if (Part.ATTACHMENT.equalsIgnoreCase(disposition)) {
            String name = part.getFileName();
            attachments.add(name == null ? "file" : MimeUtility.decodeText(name));
        } else if (part.isMimeType("multipart/*")) {
            Multipart mp = (Multipart) part.getContent();
            for (int i = 0; i < mp.getCount(); i++) {
                BodyPart child = mp.getBodyPart(i);
                collect(child, text, attachments, depth + 1);
            }
        } else if (part.isMimeType("text/plain") && text[0] == null) {
            text[0] = String.valueOf(part.getContent());
        } else if (part.isMimeType("text/html") && text[1] == null) {
            text[1] = String.valueOf(part.getContent());
        }
    }

    private static String htmlToText(String html) {
        Document doc = Jsoup.parse(html);
        doc.select("blockquote, .gmail_quote, style, script").remove();
        doc.select("br").append("\\n");
        doc.select("p, div, li, tr").append("\\n");
        return doc.text().replace("\\n", "\n").replaceAll("[ \\t]*\\n[ \\t]*", "\n").replaceAll("\\n{3,}", "\n\n").strip();
    }

    /** Drops the quoted history under a reply; keeps the whole text if nothing would be left. */
    static String stripQuoted(String body) {
        String text = body.replace("\r\n", "\n").strip();
        var m = QUOTE_HEADER.matcher(text);
        String cut = m.find() ? text.substring(0, m.start()) : text;
        cut = cut.replaceAll("(?m)(\\n>.*)+\\s*$", "").strip();
        return cut.isEmpty() ? text : cut;
    }
}
