package com.salonreview.email;

import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.Transport;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.search.ComparisonTerm;
import jakarta.mail.search.ReceivedDateTerm;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.function.Consumer;

/** The two ways mail leaves and arrives: Gmail API, or SMTP/IMAP with an app password. */
@Component
public class MailGateway {

    private static final Logger log = LoggerFactory.getLogger(MailGateway.class);

    private final GmailClient gmail;
    private final boolean ssl;

    public MailGateway(GmailClient gmail, @Value("${app.email.mail-ssl:true}") boolean ssl) {
        this.gmail = gmail;
        this.ssl = ssl;
    }

    /** Sends and returns the Message-ID the recipient will see. */
    public String send(Mailbox box, MailMessages.Outgoing message) throws IOException, MessagingException {
        if (box.provider() == Mailbox.Provider.GMAIL) {
            MimeMessage mime = MailMessages.build(Session.getInstance(new Properties()), message);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            mime.writeTo(bytes);
            // Large messages must go through Gmail's upload endpoint.
            String id = message.files() == null || message.files().isEmpty()
                    ? gmail.send(box.serviceAccountJson(), box.fromAddress(), bytes.toByteArray())
                    : gmail.upload(box.serviceAccountJson(), box.fromAddress(), bytes.toByteArray());
            try {
                String actual = gmail.messageIdHeader(box.serviceAccountJson(), box.fromAddress(), id);
                return actual == null || actual.isBlank() ? message.messageId() : actual.trim();
            } catch (IOException e) {
                log.warn("Sent, but could not read back the Message-ID for business {}: {}", box.businessId(), e.getMessage());
                return message.messageId();
            }
        }
        Session session = smtpSession(box);
        MimeMessage mime = MailMessages.build(session, message);
        try (Transport transport = session.getTransport("smtp")) {
            transport.connect(box.smtpHost(), box.smtpPort(), box.fromAddress(), box.password());
            transport.sendMessage(mime, mime.getAllRecipients());
        }
        return message.messageId();
    }

    /** Signs in without sending anything. */
    public void checkSend(Mailbox box) throws IOException, MessagingException {
        if (box.provider() == Mailbox.Provider.GMAIL) {
            gmail.accessToken(box.serviceAccountJson(), box.fromAddress(), GmailClient.SEND_SCOPE);
            return;
        }
        try (Transport transport = smtpSession(box).getTransport("smtp")) {
            transport.connect(box.smtpHost(), box.smtpPort(), box.fromAddress(), box.password());
        }
    }

    /** Checks that replies can be read. */
    public void checkReceive(Mailbox box) throws IOException, MessagingException {
        if (box.provider() == Mailbox.Provider.GMAIL) {
            gmail.accessToken(box.serviceAccountJson(), box.fromAddress(), GmailClient.READ_SCOPE);
            return;
        }
        try (Store store = imapStore(box); Folder inbox = store.getFolder("INBOX")) {
            inbox.open(Folder.READ_ONLY);
        }
    }

    /** Feeds every message received since {@code since} (IMAP: since that day) to the handler. Read-only. */
    public void receive(Mailbox box, Instant since, Consumer<MailMessages.Incoming> handler)
            throws IOException, MessagingException {
        if (box.provider() == Mailbox.Provider.GMAIL) {
            for (String id : gmail.receivedSince(box.serviceAccountJson(), box.fromAddress(), since)) {
                byte[] raw = gmail.raw(box.serviceAccountJson(), box.fromAddress(), id);
                try {
                    handler.accept(MailMessages.parse(raw));
                } catch (IOException | MessagingException e) {
                    log.warn("Unreadable message for business {}: {}", box.businessId(), e.getClass().getSimpleName());
                }
            }
            return;
        }
        try (Store store = imapStore(box); Folder inbox = store.getFolder("INBOX")) {
            inbox.open(Folder.READ_ONLY);
            Message[] found = inbox.search(new ReceivedDateTerm(ComparisonTerm.GE, Date.from(since)));
            List<Message> messages = new ArrayList<>(List.of(found));
            for (Message m : messages) {
                Date received = m.getReceivedDate();
                if (received != null && received.toInstant().isBefore(since)) continue;
                try {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    ((MimeMessage) m).writeTo(bytes);
                    handler.accept(MailMessages.parse(bytes.toByteArray()));
                } catch (IOException | MessagingException e) {
                    log.warn("Unreadable message for business {}: {}", box.businessId(), e.getClass().getSimpleName());
                }
            }
        }
    }

    private Session smtpSession(Mailbox box) {
        Properties p = new Properties();
        p.put("mail.smtp.auth", "true");
        p.put("mail.smtp.connectiontimeout", "15000");
        p.put("mail.smtp.timeout", "30000");
        p.put("mail.smtp.writetimeout", "60000");
        if (ssl) {
            // 465 is TLS from the first byte; any other port must upgrade with STARTTLS or fail.
            if (box.smtpPort() == 465) p.put("mail.smtp.ssl.enable", "true");
            else p.put("mail.smtp.starttls.required", "true");
            p.put("mail.smtp.starttls.enable", "true");
            p.put("mail.smtp.ssl.checkserveridentity", "true");
        }
        return Session.getInstance(p);
    }

    private Store imapStore(Mailbox box) throws MessagingException {
        String protocol = ssl ? "imaps" : "imap";
        Properties p = new Properties();
        p.put("mail." + protocol + ".connectiontimeout", "15000");
        p.put("mail." + protocol + ".timeout", "30000");
        p.put("mail." + protocol + ".peek", "true");
        p.put("mail." + protocol + ".ssl.checkserveridentity", "true");
        Store store = Session.getInstance(p).getStore(protocol);
        store.connect(box.imapHost(), box.imapPort(), box.fromAddress(), box.password());
        return store;
    }
}
