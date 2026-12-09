package com.salonreview.email;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import com.salonreview.config.SeoCredentialCipher;
import com.salonreview.domain.Business;
import com.salonreview.repo.BlockedNumberRepository;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.sms.SmsEventBroadcaster;
import com.salonreview.sms.SmsMessageLogService;
import com.salonreview.telegram.TelegramNotificationService;
import com.sun.net.httpserver.HttpServer;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Email in the Messages inbox against a fake Gmail and a fake SMTP/IMAP server. Real Postgres, rolled back. */
@SpringBootTest
@Transactional
class EmailMessagesInboxTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private BlockedNumberRepository blockedNumbers;
    @Autowired private SmsMessageLogService smsLog;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private EmailTemplateService templates;

    private HttpServer google;
    private GreenMail mail;
    private final List<String> googleCalls = new CopyOnWriteArrayList<>();
    private final List<byte[]> gmailSent = new CopyOnWriteArrayList<>();
    private final Map<String, byte[]> gmailInbox = new LinkedHashMap<>();
    private boolean refuseSend;

    private EmailConnectionService connections;
    private EmailService emails;
    private EmailInboxService inbox;
    private EmailStore store;
    private TelegramNotificationService telegram;
    private long b;

    @BeforeEach
    void setUp() throws Exception {
        google = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        google.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            googleCalls.add(path + (path.equals("/token") ? " " + claims(body) : ""));
            int status = 200;
            String answer;
            if (path.equals("/token")) answer = "{\"access_token\":\"fake-token\",\"expires_in\":3600}";
            else if (path.endsWith("/messages/send")) {
                if (refuseSend) {
                    status = 400;
                    answer = "{\"error\":{\"message\":\"Mail service not enabled\"}}";
                } else {
                    gmailSent.add(Base64.getUrlDecoder().decode(body.replaceAll(".*\"raw\":\"([^\"]+)\".*", "$1")));
                    answer = "{\"id\":\"g1\"}";
                }
            } else if (path.endsWith("/messages/g1")) {
                answer = "{\"payload\":{\"headers\":[{\"name\":\"Message-Id\",\"value\":\"<real-g1@mail.gmail.com>\"}]}}";
            } else if (path.endsWith("/messages")) {
                answer = "{\"messages\":[" + String.join(",", gmailInbox.keySet().stream().map(id -> "{\"id\":\"" + id + "\"}").toList()) + "]}";
            } else {
                String id = path.substring(path.lastIndexOf('/') + 1);
                answer = "{\"raw\":\"" + Base64.getUrlEncoder().encodeToString(gmailInbox.get(id)) + "\"}";
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        google.start();
        mail = new GreenMail(new ServerSetup[]{new ServerSetup(0, "127.0.0.1", "smtp"), new ServerSetup(0, "127.0.0.1", "imap")});
        mail.start();

        String url = "http://127.0.0.1:" + google.getAddress().getPort();
        MailGateway gateway = new MailGateway(new GmailClient(url, url + "/token"), false);
        connections = new EmailConnectionService(jdbc, new SeoCredentialCipher(Base64.getEncoder().encodeToString(new byte[32])), gateway);
        store = new EmailStore(jdbc);
        EmailDirectory directory = new EmailDirectory(jdbc);
        SmsEventBroadcaster events = new SmsEventBroadcaster();
        emails = new EmailService(connections, store, directory, gateway, blockedNumbers, events, jdbc, transactions, templates);
        telegram = mock(TelegramNotificationService.class);
        when(telegram.sendPlainText(anyLong(), anyString())).thenReturn(true);
        inbox = new EmailInboxService(connections, store, directory, gateway, events, telegram, jdbc, "https://app.test");
        b = businesses.save(Business.builder().name("Mail").shortCode("em-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
    }

    @AfterEach
    void tearDown() {
        google.stop(0);
        mail.stop();
    }

    private static String claims(String form) {
        String jwt = URLDecoder.decode(form.substring(form.indexOf("assertion=") + 10), StandardCharsets.UTF_8);
        return new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
    }

    private static String serviceAccount() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String key = Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
        // Assembled from parts so secret scanners do not take this throwaway key for a real one.
        String pem = "-----BEGIN " + "PRIVATE KEY-----\\n" + key + "\\n-----END " + "PRIVATE KEY-----\\n";
        return "{\"client_email\":\"sa@test.iam\",\"client_id\":\"42\",\"private_key\":\"" + pem + "\"}";
    }

    private void gmailBusiness(boolean enabled, int limit) throws Exception {
        connections.save(b, new EmailConnectionService.Update(Mailbox.Provider.GMAIL, "anna@studio.test", "Anna Kara", "Anna\nStudio",
                serviceAccount(), null, null, null, null, null, enabled, limit));
    }

    private void smtpBusiness() {
        mail.setUser("info@salon.test", "info@salon.test", "app-password");
        connections.save(b, new EmailConnectionService.Update(Mailbox.Provider.SMTP, "info@salon.test", "AK.LUX.NAILS", "AK.LUX.NAILS",
                null, "app-password", "127.0.0.1", mail.getSmtp().getPort(), "127.0.0.1", mail.getImap().getPort(), true, 40));
    }

    private static byte[] reply(String from, String subject, String body, String... headers) {
        StringBuilder s = new StringBuilder("From: Client <" + from + ">\r\nTo: anna@studio.test\r\nSubject: " + subject + "\r\n");
        for (String h : headers) s.append(h).append("\r\n");
        return s.append("Content-Type: text/plain; charset=UTF-8\r\n\r\n").append(body).toString().getBytes(StandardCharsets.UTF_8);
    }

    private static EmailService.SendRequest to(String address, String subject, String body) {
        return new EmailService.SendRequest(address, subject, body);
    }

    @Test
    @DisplayName("secrets are encrypted, never returned, and a blank field keeps the saved one")
    void secrets() throws Exception {
        gmailBusiness(false, 40);
        var settings = connections.get(b);
        assertThat(settings.serviceAccountEmail()).isEqualTo("sa@test.iam");
        assertThat(settings.toString()).doesNotContain("PRIVATE");
        assertThat(jdbc.queryForObject("SELECT gmail_service_account_encrypted FROM email_connection WHERE business_id = ?", String.class, b))
                .doesNotContain("PRIVATE").doesNotContain("sa@test.iam");
        connections.save(b, new EmailConnectionService.Update(null, null, null, "New signature", "", "", null, null, null, null, null, null));
        assertThat(connections.mailbox(b).orElseThrow().serviceAccountJson()).contains("sa@test.iam");
        assertThatThrownBy(() -> connections.save(b, new EmailConnectionService.Update(null, null, null, null, "{}", null, null, null, null, null, null, null)))
                .hasMessageContaining("not a service account key");
    }

    @Test
    @DisplayName("sending is off until switched on, and cannot be switched on without credentials")
    void offByDefault() throws Exception {
        assertThatThrownBy(() -> connections.save(b, new EmailConnectionService.Update(null, "a@studio.test", null, null, null, null, null, null, null, null, true, null)))
                .hasMessageContaining("before turning sending on");
        gmailBusiness(false, 40);
        assertThatThrownBy(() -> emails.send(b, "+16195550100", to("client@gmail.com", "Hi", "Hello"), 1L))
                .hasMessageContaining("turned off");
        assertThat(gmailSent).isEmpty();
    }

    @Test
    @DisplayName("Gmail: delegated token, headers, signature, real Message-ID, and the reply threads onto it")
    void gmailSendAndThread() throws Exception {
        gmailBusiness(true, 40);
        var sent = emails.send(b, "+16195550100", to("Client@Gmail.com", "Your visit", "Hello\n\nSee you."), 1L);
        assertThat(sent.sent()).isTrue();
        assertThat(googleCalls).anyMatch(c -> c.contains("\"sub\":\"anna@studio.test\"") && c.contains("gmail.send"));
        MimeMessage first = new MimeMessage(jakarta.mail.Session.getInstance(new Properties()), new ByteArrayInputStream(gmailSent.get(0)));
        assertThat(first.getHeader("From", null)).contains("anna@studio.test").contains("Anna Kara");
        assertThat(first.getHeader("Reply-To", null)).contains("anna@studio.test");
        assertThat(first.getContent().toString().replace("\r\n", "\n")).isEqualTo("Hello\n\nSee you.\n\n--\nAnna\nStudio");
        assertThat(first.getHeader("In-Reply-To", null)).isNull();

        emails.send(b, "+16195550100", to("client@gmail.com", "Re: Your visit", "One more thing"), 1L);
        MimeMessage second = new MimeMessage(jakarta.mail.Session.getInstance(new Properties()), new ByteArrayInputStream(gmailSent.get(1)));
        assertThat(second.getHeader("In-Reply-To", null)).isEqualTo("<real-g1@mail.gmail.com>");
        assertThat(second.getHeader("References", null)).contains("<real-g1@mail.gmail.com>");
        assertThat(second.getSubject()).isEqualTo("Re: Your visit");
        assertThat(store.thread(b, "+16195550100")).extracting(EmailStore.Email::status).containsExactly("SENT", "SENT");
    }

    @Test
    @DisplayName("guards: daily limit per person, double send, junk address, opted-out address, blocked number")
    void guards() throws Exception {
        gmailBusiness(true, 2);
        emails.send(b, "+16195550100", to("client@gmail.com", "One", "x"), 1L);
        assertThatThrownBy(() -> emails.send(b, "+16195550100", to("client@gmail.com", "One", "x"), 1L)).hasMessageContaining("just sent");
        emails.send(b, "+16195550100", to("client@gmail.com", "Two", "x"), 1L);
        assertThatThrownBy(() -> emails.send(b, "+16195550100", to("client@gmail.com", "Three", "x"), 1L)).hasMessageContaining("Daily limit");
        assertThat(emails.send(b, "+16195550100", to("client@gmail.com", "Three", "x"), 2L).sent()).isTrue();
        for (String junk : List.of("test@gmail.com", "a@example.com", "someone@gmail.con", "not-an-address", "a@b.com,c@d.com")) {
            assertThatThrownBy(() -> emails.send(b, "+16195550100", to(junk, "S", "x"), 3L)).isInstanceOf(ResponseStatusException.class);
        }
        store.suppress(b, "optout@gmail.com", "marked as spam");
        assertThatThrownBy(() -> emails.send(b, "+16195550100", to("optout@gmail.com", "S", "x"), 3L)).hasMessageContaining("marked as spam");
        blockedNumbers.save(com.salonreview.domain.BlockedNumber.builder().phoneNumber("+16195550199").build());
        assertThatThrownBy(() -> emails.send(b, "+16195550199", to("ok@gmail.com", "S", "x"), 3L)).hasMessageContaining("blocked");
        assertThat(gmailSent).hasSize(3);
    }

    @Test
    @DisplayName("a refused send is kept as FAILED with the reason and shows as a warning in the list")
    void failedSend() throws Exception {
        gmailBusiness(true, 40);
        refuseSend = true;
        var result = emails.send(b, "+16195550100", to("client@gmail.com", "Hi", "x"), 1L);
        assertThat(result.sent()).isFalse();
        assertThat(result.error()).contains("Mail service not enabled");
        var row = smsLog.conversationsPage(b, null, 10).get(0);
        assertThat(row.getLastMessageDeliveryStatus()).isEqualTo("failed");
    }

    @Test
    @DisplayName("one conversation holds texts and emails; replies mark it unread, alert once, and unknown mail is ignored")
    void inboundAndSharedList() throws Exception {
        gmailBusiness(true, 40);
        smsLog.logInbound(b, "+16195550100", "hi by text", null);
        smsLog.markThreadRead(b, "+16195550100");
        emails.send(b, "+16195550100", to("client@gmail.com", "Your visit", "Hello"), 1L);
        assertThat(smsLog.conversationsPage(b, null, 10)).singleElement().satisfies(c -> {
            assertThat(c.getLastMessageChannel()).isEqualTo("EMAIL");
            assertThat(c.getLastMessageBody()).isEqualTo("Your visit");
        });

        // A reply from another address of the same person still lands by In-Reply-To.
        gmailInbox.put("r1", reply("other@gmail.com", "Re: Your visit", "Thanks!\r\n\r\nOn Mon, Anna wrote:\r\n> Hello",
                "Message-ID: <r1@client>", "In-Reply-To: <real-g1@mail.gmail.com>"));
        gmailInbox.put("spam", reply("news@shop.test", "Sale", "Buy", "Message-ID: <s1@shop>"));
        inbox.pollAll();
        inbox.pollAll();

        assertThat(store.thread(b, "+16195550100")).filteredOn(e -> e.direction().equals("IN")).singleElement()
                .satisfies(e -> assertThat(e.body()).isEqualTo("Thanks!"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM email_message WHERE business_id = ?", Integer.class, b)).isEqualTo(2);
        assertThat(smsLog.unreadCount(b)).isEqualTo(1);
        assertThat(smsLog.conversationsPage(b, null, 10, true)).singleElement()
                .satisfies(c -> assertThat(c.getLastMessageDirection()).isEqualTo("INBOUND"));
        ArgumentCaptor<String> alert = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(1)).sendPlainText(eq(b), alert.capture());
        assertThat(alert.getValue()).contains("New email from other@gmail.com").contains("Thanks!").contains("phone=%2B16195550100");

        smsLog.markThreadRead(b, "+16195550100");
        assertThat(smsLog.unreadCount(b)).isZero();
        jdbc.update("UPDATE email_message SET manual_unread_at = NULL WHERE business_id = ?", b);
        jdbc.update("UPDATE sms_message SET created_at = now() - interval '1 hour' WHERE business_id = ?", b);
        smsLog.markThreadUnread(b, "+16195550100");
        assertThat(smsLog.unreadCount(b)).isEqualTo(1);
        assertThat(smsLog.searchConversations(b, "thanks")).extracting(SmsMessageLogService.ConversationSearchHit::phoneNumber)
                .containsExactly("+16195550100");
    }

    @Test
    @DisplayName("a client known only by email gets an email conversation; a known phone wins when there is one")
    void emailOnlyAndKnownClients() throws Exception {
        gmailBusiness(true, 40);
        jdbc.update("INSERT INTO square_customer (business_id, square_customer_id, email_address, given_name) VALUES (?, 'c1', 'only@gmail.com', 'Olive')", b);
        jdbc.update("INSERT INTO square_customer (business_id, square_customer_id, email_address, phone_number) VALUES (?, 'c2', 'both@gmail.com', '+16195550111')", b);
        gmailInbox.put("a", reply("only@gmail.com", "Question", "Do you have time?", "Message-ID: <a@c>"));
        gmailInbox.put("z", reply("both@gmail.com", "Hello", "unsubscribe", "Message-ID: <z@c>"));
        inbox.pollAll();
        assertThat(store.thread(b, "email:only@gmail.com")).hasSize(1);
        assertThat(store.thread(b, "+16195550111")).hasSize(1);
        assertThat(store.suppression(b, "both@gmail.com")).contains("the client asked to stop");
        assertThat(new EmailDirectory(jdbc).names(b, List.of("email:only@gmail.com"))).containsEntry("email:only@gmail.com", "Olive");
        assertThat(smsLog.conversationSummary(b, "email:only@gmail.com")).isPresent();
        assertThat(emails.composer(b, "email:only@gmail.com", 1L)).satisfies(c -> {
            assertThat(c.to()).isEqualTo("only@gmail.com");
            assertThat(c.subject()).isEqualTo("Re: Question");
        });
    }

    @Test
    @DisplayName("a bounce marks our email failed and stops further mail to that address")
    void bounce() throws Exception {
        gmailBusiness(true, 40);
        emails.send(b, "+16195550100", to("gone@gmail.com", "Hi", "x"), 1L);
        gmailInbox.put("n", reply("mailer-daemon@googlemail.com", "Delivery Status Notification",
                "Address not found. Original: <real-g1@mail.gmail.com>", "Message-ID: <n@g>"));
        inbox.pollAll();
        assertThat(store.thread(b, "+16195550100")).singleElement().satisfies(e -> assertThat(e.status()).isEqualTo("FAILED"));
        assertThat(store.suppression(b, "gone@gmail.com")).isPresent();
    }

    @Test
    @DisplayName("SMTP sends with our Message-ID, IMAP brings the answer back; the connection test sends nothing")
    void smtpAndImap() throws Exception {
        smtpBusiness();
        var check = connections.check(b);
        assertThat(check.sendOk()).as(check.sendMessage()).isTrue();
        assertThat(check.receiveOk()).as(check.receiveMessage()).isTrue();
        assertThat(mail.getReceivedMessages()).isEmpty();

        mail.setUser("client@gmail.com", "client@gmail.com", "x");
        var sent = emails.send(b, "+16195550100", to("client@gmail.com", "Nails", "See you"), 1L);
        assertThat(sent.sent()).as(sent.error()).isTrue();
        MimeMessage got = mail.getReceivedMessages()[0];
        assertThat(got.getHeader("From", null)).contains("AK.LUX.NAILS").contains("info@salon.test");
        String id = got.getHeader("Message-ID", null);
        assertThat(id).isEqualTo(store.thread(b, "+16195550100").get(0).messageId()).endsWith("@salon.test>");

        MimeMessage answer = new MimeMessage(jakarta.mail.Session.getInstance(new Properties()));
        answer.setFrom("client@gmail.com");
        answer.setRecipients(jakarta.mail.Message.RecipientType.TO, "info@salon.test");
        answer.setSubject("Re: Nails");
        answer.setHeader("In-Reply-To", id);
        answer.setText("Great");
        Properties smtp = new Properties();
        smtp.put("mail.smtp.host", "127.0.0.1");
        smtp.put("mail.smtp.port", String.valueOf(mail.getSmtp().getPort()));
        answer.saveChanges();
        try (jakarta.mail.Transport transport = jakarta.mail.Session.getInstance(smtp).getTransport("smtp")) {
            transport.connect();
            transport.sendMessage(answer, answer.getAllRecipients());
        }
        mail.waitForIncomingEmail(2);
        inbox.pollAll();
        assertThat(store.thread(b, "+16195550100")).extracting(EmailStore.Email::direction).containsExactly("OUT", "IN");

        connections.save(b, new EmailConnectionService.Update(null, null, null, null, null, "wrong-password", null, null, null, null, null, null));
        var refused = connections.check(b);
        assertThat(refused.sendOk()).isFalse();
        assertThat(refused.sendMessage()).doesNotContain("wrong-password");
    }

    @Test
    @DisplayName("every personal template renders from typed values with nothing foreign or broken left")
    void personalTemplates() {
        for (long business : new long[]{1L, 2L}) {
            assertThat(templates.options(business)).isNotEmpty().extracting(EmailTemplateService.Option::key)
                    .doesNotContain("pmu_thank_you_offer", "color_booster_winback_oneoff", "consultation_reengage_offer",
                            "labor_day_design_promo");
            for (var option : templates.options(business)) {
                var empty = templates.render(business, "email:nobody@nowhere.test", "nobody@nowhere.test", option.key(), Map.of());
                var rendered = templates.render(business, "email:nobody@nowhere.test", "nobody@nowhere.test", option.key(), filled(empty));
                assertThat(rendered.missing()).as(option.key()).isEmpty();
                assertThat(rendered.html()).as(option.key()).doesNotContain("*|", "{{", "<!--", "<mark", "list-manage", "href=\"#\"")
                        .doesNotContainIgnoringCase("unsubscribe").contains("Reply STOP to stop emails.");
                assertThat(rendered.text()).as(option.key()).doesNotContain("*|", "{{", "<").contains("Reply STOP to stop emails.");
                assertThat(rendered.subject()).as(option.key()).isNotBlank().doesNotContain("{", "[");
            }
        }
    }

    private static Map<String, String> filled(EmailTemplateService.Rendered r) {
        Map<String, String> values = new LinkedHashMap<>();
        for (var f : r.fields()) {
            values.put(f.key(), switch (f.type()) {
                case "url" -> "https://example.test/go?a=1&b=2";
                case "date" -> "2030-01-05";
                case "time" -> "14:30";
                case "select" -> f.options().get(0);
                default -> "Jane";
            });
        }
        return values;
    }

    @Test
    @DisplayName("a template is refused until its gaps are filled, then goes out as HTML plus text and is logged")
    void sendTemplate() throws Exception {
        long pmu = 2L;
        // The catalog is per business id, and a fresh database only has business 1.
        jdbc.update("INSERT INTO business (id, name, short_code, timezone, active) VALUES (2, 'PMU', 'tpl-pmu', 'UTC', true) "
                + "ON CONFLICT (id) DO NOTHING");
        jdbc.update("DELETE FROM email_connection WHERE business_id = ?", pmu);
        String to = "jane.template@example.test";
        long own = b;
        b = pmu;
        gmailBusiness(true, 40);
        b = own;
        var gap = new EmailService.SendRequest(to, "Hello", null, "academy_checkin", Map.of("FNAME", "Jane"));
        assertThatThrownBy(() -> emails.send(pmu, "email:" + to, gap, 7L))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Courses");
        assertThat(gmailSent).isEmpty();

        var preview = emails.preview(pmu, "email:" + to,
                new EmailService.PreviewRequest(to, "academy_checkin", Map.of("FNAME", "Jane")));
        assertThat(preview.missing()).containsExactly("Courses (separate with ;)");
        assertThat(preview.html()).contains("<mark").contains("[Courses]");

        var sent = emails.send(pmu, "email:" + to, new EmailService.SendRequest(to, preview.subject(), null, "academy_checkin",
                Map.of("FNAME", "<b>Jane</b>", "COURSES", "Brows <Basic>")), 7L);
        assertThat(sent.sent()).isTrue();
        MimeMessage mime = new MimeMessage(null, new ByteArrayInputStream(gmailSent.get(0)));
        assertThat(mime.getContentType()).startsWith("multipart/alternative");
        var parts = (jakarta.mail.Multipart) mime.getContent();
        assertThat(parts.getBodyPart(0).getContentType()).startsWith("text/plain");
        assertThat(parts.getBodyPart(1).getContentType()).startsWith("text/html");
        assertThat(String.valueOf(parts.getBodyPart(0).getContent())).contains("Brows <Basic>");
        assertThat(String.valueOf(parts.getBodyPart(1).getContent())).contains("Brows &lt;Basic&gt;", "&lt;b&gt;Jane")
                .doesNotContain("*|", "{{", "<b>Jane");
        assertThat(jdbc.queryForMap("SELECT template_key, body_text, html_body FROM email_message WHERE id = ?", sent.id()))
                .containsEntry("template_key", "academy_checkin")
                .satisfies(row -> assertThat((String) row.get("html_body")).contains("<html"));
        assertThat(emails.html(pmu, "email:" + to, sent.id())).isPresent();
        assertThat(emails.html(b, "email:" + to, sent.id())).isEmpty();
    }
}
