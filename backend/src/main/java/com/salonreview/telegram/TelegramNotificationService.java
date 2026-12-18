package com.salonreview.telegram;

import com.salonreview.metrics.ResponseTimes;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.domain.MessageAttachment;
import com.salonreview.domain.TelegramNotificationConfig;
import com.salonreview.repo.BusinessRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.List;
import java.util.Map;

/**
 * Sends the 4-hand-request Telegram alert on behalf of mani/akluxnails-home, which never see the
 * bot token themselves (see {@link com.salonreview.web.InternalNotificationController}). Hand-rolled
 * HTTP client like {@link com.salonreview.rag.VoyageClient} rather than pulling in a framework.
 *
 * <p>Unlike Voyage's embedding calls, this never throws: a missing/invalid token, blank chat_id,
 * or a Telegram-side outage must never break lead capture in the calling app — it just means the
 * alert didn't go out, logged for visibility.
 */
@Service
public class TelegramNotificationService {

    private static final Logger log = LoggerFactory.getLogger(TelegramNotificationService.class);

    // The salon (San Diego, CA) is Pacific Time — mani/akluxnails-home both send preferredStartAt
    // as UTC ISO 8601 (see their DateTimeStep pickers, which are Pacific-labeled but query/submit
    // in UTC), so it must be converted here rather than shown raw.
    private static final DateTimeFormatter PACIFIC_TIME_FORMATTER = DateTimeFormatter
            .ofPattern("EEE, MMM d, yyyy 'at' h:mm a zzz", Locale.US)
            .withZone(ZoneId.of("America/Los_Angeles"));

    private final TelegramConfigService configService;
    private final BusinessRepository businesses;
    /** The sweeper's note on a re-sent alert; stripped before judging whether the text needs a reply. */
    public static final String DELAYED_ALERT_PREFIX = "(delayed alert, the first one did not go through)\n";

    private final String publicBaseUrl;
    private final String ownerBotToken;
    private final String ownerChatId;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public TelegramNotificationService(TelegramConfigService configService, BusinessRepository businesses,
                                        @Value("${app.public-base-url}") String publicBaseUrl,
                                        @Value("${owner-alert.telegram.bot-token:}") String ownerBotToken,
                                        @Value("${owner-alert.telegram.chat-id:}") String ownerChatId) {
        this.configService = configService;
        this.businesses = businesses;
        this.publicBaseUrl = publicBaseUrl;
        this.ownerBotToken = ownerBotToken;
        this.ownerChatId = ownerChatId;
    }

    private LeadAlertContextService leadContexts;
    private TelegramAutomationLog automationLog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAutomationLog(TelegramAutomationLog automationLog) {
        this.automationLog = automationLog;
    }

    /** Runs a staff alert and records the delivery for the Automations tab. */
    private boolean tracked(Long businessId, String automationKey, String label, java.util.function.BooleanSupplier send) {
        boolean ok = send.getAsBoolean();
        if (automationLog != null && businessId != null) automationLog.record(businessId, automationKey, label, "", ok);
        return ok;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLeadContexts(LeadAlertContextService leadContexts) {
        this.leadContexts = leadContexts;
    }

    /** CRM lead facts for an alert. Fail-open: UNKNOWN when the lookup is unavailable or throws. */
    public LeadAlertContext leadContext(Long businessId, String phone, String email) {
        try {
            return leadContexts == null ? LeadAlertContext.UNKNOWN : leadContexts.lookup(businessId, phone, email);
        } catch (RuntimeException e) {
            return LeadAlertContext.UNKNOWN;
        }
    }

    public LeadAlertContext academyRequestContext(Long businessId) {
        try {
            return leadContexts == null ? LeadAlertContext.UNKNOWN : leadContexts.forAcademyRequest(businessId);
        } catch (RuntimeException e) {
            return LeadAlertContext.UNKNOWN;
        }
    }

    /** Link to open the lead in the CRM, or null when the person has no lead (no broken link). */
    public String leadUrl(LeadAlertContext ctx, String phone, Long businessId) {
        if (ctx == null || ctx.state() == LeadAlertContext.State.MISSING) return null;
        if (phone != null && !phone.replaceAll("\\D", "").isEmpty()) return leadLink(phone, businessId);
        return ctx.leadId() == null ? null : publicBaseUrl + "/admin/leads/" + ctx.leadId();
    }

    /** Compact HTML staff alert with an optional "Open lead" button. If Telegram rejects the HTML
     * (or the button), it is resent as plain text with the link inline. Never throws. */
    public boolean sendLeadAlert(Long businessId, String html, String leadUrl) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Lead Telegram alert skipped: bot token or chat id not configured for business {}", businessId);
            return false;
        }
        String label = businessLabel(businessId);
        try {
            Map<String, Object> reqBody = new java.util.HashMap<>(Map.of("chat_id", chatId, "text", label + html,
                    "parse_mode", "HTML", "disable_web_page_preview", true));
            if (leadUrl != null) {
                Map<String, Object> button = Map.of("text", LeadAlertFormat.BUTTON_TEXT, "url", leadUrl);
                reqBody.put("reply_markup", Map.of("inline_keyboard", java.util.List.of(java.util.List.of(button))));
            }
            if (postMessage(token, reqBody)) return true;
        } catch (Exception e) {
            log.warn("Lead Telegram alert (HTML) failed, retrying as plain text: {}", e.getMessage());
        }
        try {
            return postMessage(token, new java.util.HashMap<>(Map.of("chat_id", chatId,
                    "text", LeadAlertFormat.toPlain(label + html, leadUrl), "disable_web_page_preview", true)));
        } catch (Exception e) {
            log.warn("Lead Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    private boolean postMessage(String token, Map<String, Object> reqBody) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(reqBody)))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            log.warn("Lead Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
            return false;
        }
        return true;
    }

    /** Compact new-procedure alert (website booking). Lead facts are looked up fail-open. */
    public boolean sendProcedureBookingAlert(Long businessId, String services, String customer, String phone,
                                             String email, String artist, String startAtIso) {
        LeadAlertContext ctx = leadContext(businessId, phone, email);
        return sendLeadAlert(businessId, formatProcedureMessage(services, customer, phone, artist, startAtIso, ctx),
                leadUrl(ctx, phone, businessId));
    }

    static String formatProcedureMessage(String services, String customer, String phone, String artist,
                                         String startAtIso, LeadAlertContext ctx) {
        StringBuilder sb = new StringBuilder("🆕 <b>New procedure</b>");
        if (services != null && !services.isBlank()) sb.append(" · ").append(escapeHtml(services));
        sb.append('\n').append(whoLine(customer, phone));
        sb.append("\n🕐 ").append(escapeHtml(formatCompactTime(startAtIso)));
        if (artist != null && !artist.isBlank()) sb.append(" · ").append(escapeHtml(artist));
        return sb + tagsTail(ctx);
    }

    private static String tagsTail(LeadAlertContext ctx, String... extra) {
        String tags = LeadAlertFormat.tagsLine(ctx, extra);
        return tags.isEmpty() ? "" : "\n🏷 " + tags;
    }

    private static String whoLine(String name, String phone) {
        String n = name == null || name.isBlank() ? null : escapeHtml(name.strip());
        String p = phone == null || phone.isBlank() ? null : escapeHtml(formatPhoneDisplay(phone));
        if (n != null && p != null) return "👤 " + n + " · " + p;
        return "👤 " + (n != null ? n : p != null ? p : "Name not provided");
    }

    private static final DateTimeFormatter COMPACT_TIME = DateTimeFormatter
            .ofPattern("EEE, MMM d, h:mm a", Locale.US).withZone(ZoneId.of("America/Los_Angeles"));

    static String formatCompactTime(String iso) {
        try {
            return COMPACT_TIME.format(Instant.parse(iso)) + " PT";
        } catch (Exception e) {
            return iso == null ? "-" : iso;
        }
    }

    /** Plain-text message to the owner-only chat (SEO/GEO/AI-visibility reports, not for staff).
     * Never uses the business's staff chat, even when the owner chat is unset: then it only logs.
     * Never throws. The business label prefix tells the owner which business it is about. */
    public boolean sendOwnerAlert(Long businessId, String text) {
        return sendOwnerAlert(businessId, text, null);
    }

    /** Owner alert in Telegram HTML (callers escape their own text). */
    public boolean sendOwnerHtmlAlert(Long businessId, String html) {
        return sendOwnerAlert(businessId, html, "HTML");
    }

    private boolean sendOwnerAlert(Long businessId, String text, String parseMode) {
        if (ownerBotToken == null || ownerBotToken.isBlank() || ownerChatId == null || ownerChatId.isBlank()) {
            log.warn("Owner alert skipped: OWNER_ALERT_TELEGRAM_BOT_TOKEN / OWNER_ALERT_TELEGRAM_CHAT_ID not configured");
            return false;
        }
        try {
            Map<String, Object> body = new java.util.HashMap<>(Map.of("chat_id", ownerChatId, "text", businessLabel(businessId) + text,
                    "disable_web_page_preview", true));
            if (parseMode != null) body.put("parse_mode", parseMode);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + ownerBotToken + "/sendMessage"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Owner alert send failed: HTTP {}", res.statusCode());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Owner alert send failed (caller unaffected): {}", e.getClass().getSimpleName());
            return false;
        }
    }

    /** "🏢 &lt;business name&gt;\n" prefix — both businesses currently share one staff Telegram
     * chat (same bot, same chat id), so without this a message has no reliable way to say which
     * business it's about (2026-09-16 owner request). Empty string — no prefix, no extra line —
     * if the business can't be resolved; a missing label is cosmetic, never a reason to fail the
     * whole alert. Package-private for direct unit testing, same convention as {@link #formatMessage}. */
    String businessLabel(Long businessId) {
        // escapeHtml is a no-op for both real business names today (neither contains &/</>), but
        // costs nothing and keeps this safe for the one send method (sendInboundSmsAlert) that
        // actually uses Telegram's HTML parse_mode — the other send methods here are plain text,
        // where escaping is equally harmless.
        return businesses.findById(businessId).map(b -> "🏢 " + escapeHtml(b.getName()) + "\n").orElse("");
    }

    Map<String, Object> plainTextBody(String chatId, Long businessId, String text) {
        String label = businesses.findById(businessId).map(b -> "🏢 " + b.getName() + "\n").orElse("");
        return Map.of("chat_id", chatId, "text", label + text, "disable_web_page_preview", true);
    }

    /** Plain-text message to the business's chat (AI-visibility weekly digest,
     * openspec/changes/ai-visibility-monitoring design.md D8). Same never-throws contract as the
     * alerts below; link previews off so the dashboard link doesn't expand into a card. */
    public boolean sendPlainText(Long businessId, String text) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Telegram message skipped: bot token or chat id not configured for business {}", businessId);
            return false;
        }
        try {
            Map<String, Object> body = plainTextBody(chatId, businessId, text);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Telegram message send failed: HTTP {} {}", res.statusCode(), res.body());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Telegram message send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    /** Returns {@code true} only on a confirmed successful send — never throws. */
    public boolean sendFourHandRequestAlert(Long businessId, FourHandRequestNotification n) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("4-hand Telegram alert skipped — bot token or chat id not configured");
            return false;
        }

        try {
            Map<String, Object> body = Map.of("chat_id", chatId, "text", businessLabel(businessId) + formatMessage(n));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("4-hand Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("4-hand Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    /** Alerts managers/owner (same Telegram chat as the 4-hand alert — see
     * openspec/changes/sms-automations-hub) whenever a customer texts the salon's number, whether
     * or not it matched a pending automation reply — a customer reply always needs a human's
     * attention, not just a dashboard entry nobody's watching. {@code customerName} is
     * best-effort (resolved by the caller — see {@code TwilioInboundSmsController}), null when no
     * name could be resolved for this phone number; the alert falls back to just the formatted
     * phone number as its header in that case. Includes a tappable deep link straight into that
     * customer's thread on {@code /admin/messages} (see MessagesView's {@code ?phone=} handling),
     * so reading the alert and replying is one tap, not "open the app, find the right
     * conversation." Never throws, same contract as {@link #sendFourHandRequestAlert}. */
    public boolean sendInboundSmsAlert(Long businessId, String phoneNumber, String customerName, String body, String automationKey) {
        return sendInboundSmsAlert(businessId, phoneNumber, customerName, body, automationKey, null);
    }

    /** Same alert, plus an optional line saying the text came from the website's Text button
     * (page and traffic source, see SmsWebsiteLeadService); null for any other text. */
    public boolean sendInboundSmsAlert(Long businessId, String phoneNumber, String customerName, String body,
                                       String automationKey, String websiteContext) {
        return sendInboundSmsAlert(businessId, phoneNumber, customerName, body, automationKey, websiteContext, 0, List.of());
    }

    /** With MMS attachments (owner request 2026-10-12: a photo-only text arrived as an empty alert).
     * The alert says how many attachments came in, then each image follows as its own Telegram
     * photo (uploaded from our stored bytes, so Telegram never has to reach our server). */
    public boolean sendInboundSmsAlert(Long businessId, String phoneNumber, String customerName, String body, String automationKey, String websiteContext, int attachmentCount, List<MessageAttachment> media) {
        return sendInboundSmsAlert(businessId, phoneNumber, customerName, body, automationKey, websiteContext, attachmentCount, media, Instant.now());
    }

    /** With the time the text arrived, shown in the alert with its date: a client who writes "tomorrow at 2" or "Thursday" can
     * only be understood next to the day she wrote it (a re-sent alert comes later than the text). */
    public boolean sendInboundSmsAlert(Long businessId, String phoneNumber, String customerName, String body, String automationKey, String websiteContext, int attachmentCount, List<MessageAttachment> media, Instant receivedAt) {
        return tracked(businessId, "inbound_sms_alert", "", () -> sendInboundSmsAlert0(businessId, phoneNumber, customerName, body, automationKey, websiteContext, attachmentCount, media, receivedAt));
    }

    private boolean sendInboundSmsAlert0(Long businessId, String phoneNumber, String customerName, String body,
                                       String automationKey, String websiteContext, int attachmentCount,
                                       List<MessageAttachment> media, Instant receivedAt) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Inbound-SMS Telegram alert skipped — bot token or chat id not configured");
            return false;
        }

        try {
            LeadAlertContext ctx = leadContext(businessId, phoneNumber, null);
            if (ctx.found() && ctx.name() != null && !ctx.name().replaceAll("[^A-Za-z\\p{L}]", "").isEmpty()) customerName = ctx.name();
            Long leadId = ctx.found() ? ctx.leadId() : null;
            String inbound = formatInboundSmsAlert(phoneNumber, customerName, body, automationKey, websiteContext, businessId,
                    attachmentCount, media, leadId, receivedAt);
            String tags = LeadAlertFormat.tagsLine(ctx);
            Map<String, Object> reqBody = Map.of("chat_id", chatId,
                    "text", businessLabel(businessId) + LeadAlertFormat.insertAfterFirstLine(inbound, tags.isEmpty() ? tags : "🏷 " + tags),
                    "parse_mode", "HTML", "disable_web_page_preview", true);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(reqBody)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Inbound-SMS Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
                return sendInboundPlainFallback(businessId, phoneNumber, customerName, body);
            }
            sendPhotos(token, chatId, media);
            return true;
        } catch (Exception e) {
            log.warn("Inbound-SMS Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return sendInboundPlainFallback(businessId, phoneNumber, customerName, body);
        }
    }

    /** Last resort when the formatted alert fails (HTML rejected, timeout): the message text must
     * still reach staff, so send it as plain text with no formatting. */
    private boolean sendInboundPlainFallback(Long businessId, String phoneNumber, String customerName, String body) {
        String who = customerName != null && !customerName.isBlank() ? customerName + " " : "";
        return sendPlainText(businessId, "New message from " + who + formatPhoneDisplay(phoneNumber) + ":\n\n" + body);
    }

    /** Package-private for direct unit testing, same convention as {@link #formatMessage}. Telegram's
     * HTML parse mode (see the {@code sendMessage} call above) is what makes the name bold and the
     * link actually tappable — every piece of caller-supplied text is HTML-escaped first so a stray
     * {@code <}/{@code &} in a customer's own message can't break the formatting or, worse, get
     * silently swallowed by Telegram's parser. */
    String formatInboundSmsAlert(String phoneNumber, String customerName, String body, String automationKey) {
        return formatInboundSmsAlert(phoneNumber, customerName, body, automationKey, null);
    }

    String formatInboundSmsAlert(String phoneNumber, String customerName, String body, String automationKey,
                                 String websiteContext) {
        return formatInboundSmsAlert(phoneNumber, customerName, body, automationKey, websiteContext, null);
    }

    String formatInboundSmsAlert(String phoneNumber, String customerName, String body, String automationKey,
                                 String websiteContext, Long businessId) {
        return formatInboundSmsAlert(phoneNumber, customerName, body, automationKey, websiteContext, businessId, 0, List.of());
    }

    String formatInboundSmsAlert(String phoneNumber, String customerName, String body, String automationKey,
                                 String websiteContext, Long businessId, int attachmentCount, List<MessageAttachment> media) {
        return formatInboundSmsAlert(phoneNumber, customerName, body, automationKey, websiteContext, businessId, attachmentCount, media, null);
    }

    /** With the CRM lead id: the client's name in the header links straight to that lead and the footer
     * links to the needs-reply list. The "Need to reply" line and link appear only when the text is in that queue by the
     * same rules ({@link ResponseTimes#needsHumanReply}); a rating or courtesy answering an automation is just information. */
    String formatInboundSmsAlert(String phoneNumber, String customerName, String body, String automationKey,
                                 String websiteContext, Long businessId, int attachmentCount, List<MessageAttachment> media, Long leadId) {
        return formatInboundSmsAlert(phoneNumber, customerName, body, automationKey, websiteContext, businessId,
                attachmentCount, media, leadId, null);
    }

    private static final java.time.format.DateTimeFormatter RECEIVED_AT =
            java.time.format.DateTimeFormatter.ofPattern("EEE, MMM d, h:mm a", java.util.Locale.US);

    /** {@code receivedAt} null: no time line (the callers that do not know it). Shown in the salon's time zone. */
    String formatInboundSmsAlert(String phoneNumber, String customerName, String body, String automationKey,
                                 String websiteContext, Long businessId, int attachmentCount, List<MessageAttachment> media, Long leadId,
                                 Instant receivedAt) {
        String displayPhone = formatPhoneDisplay(phoneNumber);
        boolean named = customerName != null && !customerName.isBlank();
        String who = escapeHtml(named ? customerName : displayPhone);
        if (leadId != null) who = "<a href=\"" + escapeHtml(leadLinkById(leadId, businessId)) + "\">" + who + "</a>";
        StringBuilder sb = new StringBuilder("📩 <b>New message from ").append(who).append("</b>\n");
        boolean afterAutomation = automationKey != null && !automationKey.isBlank();
        String judged = body != null && body.startsWith(DELAYED_ALERT_PREFIX) ? body.substring(DELAYED_ALERT_PREFIX.length()) : body;
        boolean needsReply = ResponseTimes.needsHumanReply(judged, attachmentCount > 0, afterAutomation);
        if (needsReply) {
            sb.append("⏳ <b>Need to reply</b>\n");
        } else if (afterAutomation && "checkout_review_request".equals(automationKey) && ResponseTimes.isLowRatingReply(judged)) {
            sb.append("⚠️ <b>Low rating</b>\n");
        }
        if (named) {
            sb.append("📱 ").append(escapeHtml(displayPhone)).append('\n');
        }
        if (automationKey != null && !automationKey.isBlank()) {
            sb.append("↩️ Reply to: ").append(escapeHtml(automationKey.replace('_', ' '))).append('\n');
        }
        if (websiteContext != null && !websiteContext.isBlank()) {
            sb.append(escapeHtml(websiteContext)).append('\n');
        }
        if (receivedAt != null) {
            sb.append("🕒 ").append(RECEIVED_AT.format(receivedAt.atZone(java.time.ZoneId.of("America/Los_Angeles")))).append('\n');
        }
        if (body != null && !body.isBlank()) {
            sb.append("\n“").append(escapeHtml(body)).append("”\n");
        }
        String attachments = attachmentLine(attachmentCount, media);
        if (attachments != null) sb.append(body != null && !body.isBlank() ? "" : "\n").append(attachments).append('\n');
        sb.append('\n');
        sb.append("<a href=\"").append(escapeHtml(chatLink(phoneNumber, businessId))).append("\">💬 Open chat</a>");
        String lead = leadId != null ? leadLinkById(leadId, businessId) : leadLink(phoneNumber, businessId);
        sb.append("  ·  <a href=\"").append(escapeHtml(lead)).append("\">🧲 Open lead</a>");
        if (needsReply) {
            sb.append("  ·  <a href=\"").append(escapeHtml(needsReplyLink(businessId))).append("\">📋 Need to reply</a>");
        }
        return sb.toString();
    }

    /** The salon's own admin inbox, deep-linked straight to this customer's thread — see
     * MessagesView's {@code ?phone=} handling on the frontend. Package-private for direct unit
     * testing. */
    String chatLink(String phoneNumber) {
        return chatLink(phoneNumber, null);
    }

    /** With the business the text came to (2026-10-07): the inbox switches a manager who works for
     * both studios to that business before opening the thread (AdminMenu's ?business= handling). */
    String chatLink(String phoneNumber, Long businessId) {
        return publicBaseUrl + "/admin/messages?phone=" + URLEncoder.encode(phoneNumber, StandardCharsets.UTF_8)
                + (businessId == null ? "" : "&business=" + businessId);
    }

    /** The intake-form board in the CRM, opened for this business. */
    public String intakeBoardLink(Long businessId) {
        return publicBaseUrl + "/admin/intake" + (businessId == null ? "" : "?business=" + businessId);
    }

    /** Direct link to one lead's card (ids of merged duplicate rows redirect to the primary lead). */
    String leadLinkById(Long leadId, Long businessId) {
        return publicBaseUrl + "/admin/leads/" + leadId + (businessId == null ? "" : "?business=" + businessId);
    }

    String needsReplyLink(Long businessId) {
        return publicBaseUrl + "/admin/leads?" + (businessId == null ? "" : "business=" + businessId + "&") + "tab=needs-reply";
    }

    /** Same link for callers outside this package (the promo morning list): null when there is no phone. */
    public String leadLinkForPhone(String phoneNumber, Long businessId) {
        return phoneNumber == null || phoneNumber.replaceAll("\\D", "").isEmpty() ? null : leadLink(phoneNumber, businessId);
    }

    /** Leads CRM entry for this phone; the page resolves the phone to the lead (see /admin/leads/open). */
    String leadLink(String phoneNumber, Long businessId) {
        return publicBaseUrl + "/admin/leads/open?phone=" + URLEncoder.encode(phoneNumber, StandardCharsets.UTF_8)
                + (businessId == null ? "" : "&business=" + businessId);
    }

    /** US-formatted "(858) 555-0100" for readability — falls back to the raw value for anything
     * that isn't a plain 10/11-digit US number (a short code, an already-odd value) rather than
     * mangling it. Package-private for direct unit testing. */
    static String formatPhoneDisplay(String phoneNumber) {
        if (phoneNumber == null) return "";
        String digits = phoneNumber.replaceAll("[^0-9]", "");
        if (digits.length() == 11 && digits.startsWith("1")) digits = digits.substring(1);
        if (digits.length() != 10) return phoneNumber;
        return "(" + digits.substring(0, 3) + ") " + digits.substring(3, 6) + "-" + digits.substring(6);
    }

    /** The handful of characters Telegram's HTML parse mode treats specially — see
     * https://core.telegram.org/bots/api#html-style. Package-private for direct unit testing. */
    public static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Alerts staff that a customer just booked under the same-day-rebooking promo (see
     * openspec/changes/same-day-rebooking-discount design.md D7) — the customer is now
     * auto-enrolled in the Square discount group, but staff still need to know NOT to also apply
     * the old manual "Same day rebooking discount" (would stack to $20 off). Never throws, same
     * contract as {@link #sendFourHandRequestAlert}. */
    public boolean sendRebookingPromoAlert(Long businessId, String customerName, String phoneNumber, String appointmentStartAt, String technicianName) {
        return tracked(businessId, "rebooking_promo_alert", "", () -> sendRebookingPromoAlert0(businessId, customerName, phoneNumber, appointmentStartAt, technicianName));
    }

    private boolean sendRebookingPromoAlert0(Long businessId, String customerName, String phoneNumber, String appointmentStartAt,
                                              String technicianName) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Rebooking-promo Telegram alert skipped — bot token or chat id not configured");
            return false;
        }

        String text = businessLabel(businessId) + "🎁 Same-day rebooking discount booked\n"
                + "Name: " + (customerName == null ? "—" : customerName) + '\n'
                + "Phone: " + (phoneNumber == null ? "—" : phoneNumber) + '\n'
                + "Technician: " + (technicianName == null || technicianName.isBlank() ? "—" : technicianName) + '\n'
                + "Appointment: " + formatPreferredTime(appointmentStartAt) + '\n'
                + "⚠️ Auto-discount ($10) already applies at checkout — do NOT also apply the "
                + "manual 'Same day rebooking discount' or they'll get $20 off, not $10.";
        try {
            Map<String, Object> reqBody = Map.of("chat_id", chatId, "text", text);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(reqBody)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Rebooking-promo Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Rebooking-promo Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    /** Alerts the business's staff Telegram channel when a customer's booking lands very close to
     * its own start time — see {@code SameDayBookingAlertService}, which decides what counts as
     * "very close" and resolves {@code providerNames}/{@code customerName} before calling this.
     * Business-scoped via {@code businessId} (not {@link #sendFourHandRequestAlert} and friends'
     * always-{@code legacySmsBusiness()} shortcut) — this fires from a real per-business webhook,
     * so it must never alert business A's channel about business B's booking. Never throws, same
     * contract as every other send method here. */
    public boolean sendSameDayBookingAlert(Long businessId, String providerNames, String customerName, String appointmentStartAt, Duration leadTime) {
        return tracked(businessId, "same_day_booking_alert", "", () -> sendSameDayBookingAlert0(businessId, providerNames, customerName, appointmentStartAt, leadTime));
    }

    private boolean sendSameDayBookingAlert0(Long businessId, String providerNames, String customerName,
                                            String appointmentStartAt, Duration leadTime) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Same-day-booking Telegram alert skipped — bot token or chat id not configured for business {}", businessId);
            return false;
        }

        String text = businessLabel(businessId) + formatSameDayBookingMessage(providerNames, customerName, appointmentStartAt, leadTime);
        try {
            Map<String, Object> reqBody = Map.of("chat_id", chatId, "text", text);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(reqBody)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Same-day-booking Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Same-day-booking Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    /** English on top, a Russian translation below a divider — the salon's manager (the one who
     * actually watches this shared staff channel, see {@code SameDayBookingAlertService}) reads
     * Russian day to day, and the message is an instruction to *them*, not just a fact dump: check
     * the provider actually saw it, and take the client over personally if the provider can't make
     * it. Deliberately avoids gendered pronouns in English (a provider's gender isn't stored
     * anywhere in this codebase) — Russian handles the same ambiguity with the informal "видел(а)"/
     * "недоступен(на)" construction rather than guessing one gender. Package-private for direct
     * unit testing, same convention as {@link #formatLeadTime}/{@link #formatMessage}. */
    static String formatSameDayBookingMessage(String providerNames, String customerName,
                                                String appointmentStartAt, Duration leadTime) {
        String lead = formatLeadTime(leadTime);
        String client = customerName == null ? "—" : customerName;
        String when = formatPreferredTime(appointmentStartAt);
        boolean multipleProviders = providerNames.contains(",");

        String en = "⚠️ Last-minute booking — only " + lead + " notice\n"
                + "👤 Client: " + client + "\n"
                + "💇 Provider: " + providerNames + "\n"
                + "🕐 Appointment: " + when + "\n\n"
                + "Please make sure " + providerNames + " " + (multipleProviders ? "have" : "has")
                + " seen this. If unavailable, please reach out to " + client + " and handle it yourself.";

        String ru = "⚠️ Срочная запись — предупреждение всего " + lead + "\n"
                + "👤 Клиент: " + client + "\n"
                + "💇 Мастер: " + providerNames + "\n"
                + "🕐 Запись: " + when + "\n\n"
                + "Пожалуйста, убедитесь, что " + providerNames + " видел(а) это сообщение. "
                + "Если недоступен(на) — свяжитесь с " + client + " и обработайте лично.";

        return en + "\n\n—\n\n" + ru;
    }

    /** Alerts a business's staff Telegram channel the moment a customer's card fails to charge —
     * a genuine decline (their card/bank said no) or a failure on our own side (Square API error,
     * bad request, etc.), distinguished by {@code n.clientError()} so staff know whether to expect
     * the customer to just retry themselves or whether something needs actual investigation.
     * Business-scoped via {@code businessId} (resolved by the caller — see
     * {@code InternalNotificationController#resolveBusiness}), same pattern as
     * {@link #sendSameDayBookingAlert}. Never throws, same contract as every other send method
     * here. */
    public boolean sendPaymentFailedAlert(Long businessId, PaymentFailedNotification n) {
        return tracked(businessId, "payment_failed_alert", "", () -> sendPaymentFailedAlert0(businessId, n));
    }

    private boolean sendPaymentFailedAlert0(Long businessId, PaymentFailedNotification n) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Payment-failed Telegram alert skipped — bot token or chat id not configured for business {}", businessId);
            return false;
        }

        boolean hasPhone = n.phoneNumber() != null && !n.phoneNumber().replaceAll("\\D", "").isEmpty();
        String text = businessLabel(businessId) + formatPaymentFailedMessage(n)
                + (hasPhone ? "\n\nOpen lead: " + leadLink(n.phoneNumber(), businessId) : "");
        try {
            Map<String, Object> reqBody = Map.of("chat_id", chatId, "text", text);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(reqBody)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Payment-failed Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Payment-failed Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    /** Card-on-file page alerts (akluxnails.com/card): a card saved (with any warning signs, such
     * as a prepaid card or a cardholder name that doesn't match), a card refused by Square/the bank,
     * or the page pausing itself after a burst of failures (possible card testing). Same shared
     * staff chat and never-throws contract as every other send method here. */
    public boolean sendCardOnFileAlert(Long businessId, CardOnFileNotification n) {
        return tracked(businessId, "card_on_file_alert", "", () -> sendCardOnFileAlert0(businessId, n));
    }

    private boolean sendCardOnFileAlert0(Long businessId, CardOnFileNotification n) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Card-on-file Telegram alert skipped: bot token or chat id not configured for business {}", businessId);
            return false;
        }
        String text = businessLabel(businessId) + formatCardOnFileMessage(n);
        try {
            Map<String, Object> reqBody = Map.of("chat_id", chatId, "text", text);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(reqBody)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Card-on-file Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Card-on-file Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    /** English on top, Russian below a divider, same as {@link #formatPaymentFailedMessage}.
     * Package-private for direct unit testing. */
    static String formatCardOnFileMessage(CardOnFileNotification n) {
        String client = blankToDash(n.customerName());
        String phone = blankToDash(n.phoneNumber());
        String email = n.email() == null || n.email().isBlank() ? "" : "📧 " + n.email() + "\n";
        String card = (n.cardBrand() == null ? "Card" : n.cardBrand()) + (n.last4() == null ? "" : " •••• " + n.last4())
                + (n.cardType() == null ? "" : ", " + n.cardType())
                + (n.expiry() == null ? "" : ", exp " + n.expiry());
        String attempts = n.failedAttempts() == null || n.failedAttempts() <= 0 ? "" : String.valueOf(n.failedAttempts());
        java.util.List<String> warnings = n.warnings() == null ? java.util.List.of() : n.warnings();
        String code = n.errorCode() == null || n.errorCode().isBlank() ? "" : " (" + n.errorCode() + ")";
        String reasonEn = blankToDash(languagePart(n.errorMessage(), false)) + code;
        String reasonRu = blankToDash(languagePart(n.errorMessage(), true)) + code;

        String en;
        String ru;
        switch (n.event()) {
            case SAVED -> {
                en = (warnings.isEmpty() ? "✅ Card on file added" : "⚠️ Card on file added, please check") + "\n"
                        + "👤 Client: " + client + "\n📱 Phone: " + phone + "\n" + email
                        + "💳 " + card
                        + (warnings.isEmpty() ? "" : "\n" + warnings.stream().map(w -> "⚠️ " + languagePart(w, false)).collect(java.util.stream.Collectors.joining("\n")));
                ru = (warnings.isEmpty() ? "✅ Клиент добавил карту" : "⚠️ Клиент добавил карту, проверьте") + "\n"
                        + "👤 Клиент: " + client + "\n📱 Телефон: " + phone + "\n" + email
                        + "💳 " + card
                        + (warnings.isEmpty() ? "" : "\n" + warnings.stream().map(w -> "⚠️ " + languagePart(w, true)).collect(java.util.stream.Collectors.joining("\n")));
            }
            case DECLINED -> {
                en = "❌ Card on file refused\n"
                        + "👤 Client: " + client + "\n📱 Phone: " + phone + "\n" + email
                        + "❌ Reason: " + reasonEn
                        + (attempts.isEmpty() ? "" : "\n🔁 Failed tries (last hour): " + attempts)
                        + "\n\nThe card was NOT saved. If they don't succeed, reach out before the appointment.";
                ru = "❌ Карта не принята\n"
                        + "👤 Клиент: " + client + "\n📱 Телефон: " + phone + "\n" + email
                        + "❌ Причина: " + reasonRu
                        + (attempts.isEmpty() ? "" : "\n🔁 Неудачных попыток за час: " + attempts)
                        + "\n\nКарта НЕ сохранена. Если клиент так и не добавит карту, свяжитесь с ним до записи.";
            }
            default -> {
                en = "🚨 Card page paused\n"
                        + "Too many refused cards in a short time" + (attempts.isEmpty() ? "" : " (" + attempts + ")")
                        + ". This looks like card testing by a bot, so akluxnails.com/card stopped accepting cards for an hour. "
                        + "Nothing was charged. Clients can still book; their card step in the booking flow is unaffected.";
                ru = "🚨 Страница карты на паузе\n"
                        + "Слишком много отклонённых карт за короткое время" + (attempts.isEmpty() ? "" : " (" + attempts + ")")
                        + ". Похоже на проверку украденных карт ботом, поэтому akluxnails.com/card не принимает карты час. "
                        + "Ничего не списано. Запись на сайте работает как обычно.";
            }
        }
        return en + "\n\n· · ·\n\n" + ru;
    }

    /** akluxnails-home sends reasons and warnings as "English / Russian"; each language section
     * shows only its own half. A string without the separator is shown as is in both. */
    static String languagePart(String s, boolean russian) {
        if (s == null) return null;
        int i = s.indexOf(" / ");
        if (i < 0) return s;
        return russian ? s.substring(i + 3).trim() : s.substring(0, i).trim();
    }

    private static String blankToDash(String s) {
        return s == null || s.isBlank() ? "-" : s;
    }

    /** English on top, Russian below a divider — same reasoning and audience as
     * {@link #formatSameDayBookingMessage}. Package-private for direct unit testing. */
    static String formatPaymentFailedMessage(PaymentFailedNotification n) {
        String client = n.customerName() == null || n.customerName().isBlank() ? "—" : n.customerName();
        String phone = n.phoneNumber() == null || n.phoneNumber().isBlank() ? "—" : n.phoneNumber();
        String amount = n.amount() == null ? "—" : formatEstimatedPrice(n.amount());
        String reason = n.errorMessage() == null || n.errorMessage().isBlank() ? "Unknown error" : n.errorMessage();
        String reasonWithCode = n.errorCode() == null || n.errorCode().isBlank() ? reason : reason + " (" + n.errorCode() + ")";

        String en = "⚠️ Payment failed\n"
                + "👤 Client: " + client + "\n"
                + "📱 Phone: " + phone + "\n"
                + "💳 Attempted: " + amount + " for " + n.serviceName() + "\n"
                + "❌ Reason: " + reasonWithCode + "\n\n"
                + (n.clientError()
                        ? "This looks like a card/client-side issue — they may just need to try a different card."
                        : "⚠️ This looks like a problem on our side — please check Square / the booking system.");

        String ru = "⚠️ Ошибка оплаты\n"
                + "👤 Клиент: " + client + "\n"
                + "📱 Телефон: " + phone + "\n"
                + "💳 Попытка оплаты: " + amount + " за " + n.serviceName() + "\n"
                + "❌ Причина: " + reasonWithCode + "\n\n"
                + (n.clientError()
                        ? "Похоже, проблема на стороне карты/клиента — возможно, стоит попробовать другую карту."
                        : "⚠️ Похоже, проблема на нашей стороне — проверьте Square / систему записи.");

        return en + "\n\n—\n\n" + ru;
    }

    /** Alerts a business's staff Telegram channel the moment a customer books a free PMU
     * consultation — the {@code consultation_lead_sms} automation already text-confirms the
     * customer (see {@code SmsAutomationRegistry}), but until now staff had no visibility that a
     * booking had happened at all (2026-09-25 owner report: "нам приходило оповещение также помимо
     * СМС"). Same shared staff chat as every other business-2 alert here (payment-failed, same-day
     * booking, provider-schedule-closure). Business-scoped via {@code businessId}, same pattern as
     * {@link #sendPaymentFailedAlert}. Never throws, same contract as every other send method here. */
    public boolean sendConsultationRequestAlert(Long businessId, ConsultationRequestNotification n) {
        LeadAlertContext ctx = leadContext(businessId, n.phoneNumber(), null);
        boolean hasPhone = n.phoneNumber() != null && !n.phoneNumber().replaceAll("\\D", "").isEmpty();
        String chat = hasPhone ? chatLink(n.phoneNumber(), businessId) : null;
        String lead = ctx.found() && ctx.leadId() != null ? leadLinkById(ctx.leadId(), businessId)
                : hasPhone ? leadLink(n.phoneNumber(), businessId) : leadUrl(ctx, n.phoneNumber(), businessId);
        return sendLeadAlert(businessId, formatConsultationRequestMessage(n, ctx, chat, lead), lead);
    }

    /** Plain-text staff alert (online booking health checks, BookingHealthCheckScheduler). Same
     * staff chat and never-throws contract as every other send method here. */
    public boolean sendPlainAlert(Long businessId, String text) {
        return sendPlainAlert(businessId, text, null, null);
    }

    /** {@link #sendPlainAlert(Long, String)} plus one URL button under the message (skipped when
     * {@code buttonUrl} is null), e.g. the academy lead "Stop follow-ups" link. */
    public boolean sendPlainAlert(Long businessId, String text, String buttonText, String buttonUrl) {
        return sendPlainAlert(businessId, text, buttonText, buttonUrl, null, null);
    }

    /** Same, with an optional second button on the same row (skipped when its URL is null). */
    public boolean sendPlainAlert(Long businessId, String text, String buttonText, String buttonUrl,
                                  String button2Text, String button2Url) {
        return sendStaffAlert(businessId, text, buttonText, buttonUrl, button2Text, button2Url, null);
    }

    /** Staff alert in Telegram HTML (callers escape their own text), so names can be tappable links. */
    public boolean sendHtmlAlert(Long businessId, String html, String buttonText, String buttonUrl) {
        return sendStaffAlert(businessId, html, buttonText, buttonUrl, null, null, "HTML");
    }

    private boolean sendStaffAlert(Long businessId, String text, String buttonText, String buttonUrl,
                                   String button2Text, String button2Url, String parseMode) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Telegram alert skipped: bot token or chat id not configured for business {}", businessId);
            return false;
        }
        try {
            Map<String, Object> reqBody = new java.util.HashMap<>(Map.of("chat_id", chatId, "text", businessLabel(businessId) + text,
                    "disable_web_page_preview", true));
            if (parseMode != null) reqBody.put("parse_mode", parseMode);
            java.util.List<Map<String, Object>> row = new java.util.ArrayList<>();
            if (buttonUrl != null) row.add(Map.of("text", buttonText, "url", buttonUrl));
            if (button2Url != null) row.add(Map.of("text", button2Text, "url", button2Url));
            if (!row.isEmpty()) reqBody.put("reply_markup", Map.of("inline_keyboard", java.util.List.of(row)));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(reqBody)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    /** "Thinking it over" alert for the consultation_follow_up sequence (owner request 2026-10-06):
     * the day after a consultation with no procedure booked, staff see who is about to get the
     * artist's follow-up texts, with a URL button that stops the sequence for this client (not a
     * candidate, consultation didn't happen, she'll come back later). A URL button, not a callback
     * button: this bot has no update handler, and the link works from any staff member's phone.
     * Same staff chat and never-throws contract as every other send method here. */
    public boolean sendConsultationFollowUpAlert(Long businessId, String customerName, String artistName, java.time.Instant consultationStart, String stopUrl) {
        return tracked(businessId, "consultation_followup_alert", "", () -> sendConsultationFollowUpAlert0(businessId, customerName, artistName, consultationStart, stopUrl));
    }

    private boolean sendConsultationFollowUpAlert0(Long businessId, String customerName, String artistName,
                                                 java.time.Instant consultationStart, String stopUrl) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Consultation follow-up Telegram alert skipped: bot token or chat id not configured for business {}", businessId);
            return false;
        }
        String text = businessLabel(businessId) + formatConsultationFollowUpMessage(customerName, artistName, consultationStart);
        try {
            Map<String, Object> reqBody = new java.util.HashMap<>(Map.of("chat_id", chatId, "text", text, "disable_web_page_preview", true));
            if (stopUrl != null) {
                Map<String, Object> button = Map.of("text", "🚫 Don't message this client / Не писать клиенту", "url", stopUrl);
                reqBody.put("reply_markup", Map.of("inline_keyboard", java.util.List.of(java.util.List.of(button))));
            }
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(reqBody)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Consultation follow-up Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Consultation follow-up Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    /** Package-private for direct unit testing. */
    static String formatConsultationFollowUpMessage(String customerName, String artistName, java.time.Instant consultationStart) {
        String client = customerName == null || customerName.isBlank() ? "Client" : customerName;
        String artist = artistName == null || artistName.isBlank() ? "the artist" : artistName;
        String artistRu = artistName == null || artistName.isBlank() ? "мастера" : artistName;
        String when = consultationStart == null ? "?" : formatPreferredTime(consultationStart.toString());
        String en = "💭 Thinking it over: " + client + "\n"
                + "Consultation with " + artist + " (" + when + "), no procedure booked yet.\n"
                + "Tomorrow they get a follow-up text from " + artist + ". Tap the button if they shouldn't get "
                + "messages: not a candidate, the consultation didn't happen, or they'll come back on their own.";
        String ru = "💭 Думает: " + client + "\n"
                + "Консультация с " + artist + " (" + when + "), на процедуру пока не записан(а).\n"
                + "Завтра клиенту уйдёт SMS от " + artistRu + ". Если писать не нужно (не подходит, консультация не "
                + "состоялась, клиент сам вернётся позже), нажмите кнопку.";
        return en + "\n\n-----\n\n" + ru;
    }

    /** English on top, Russian below a divider — same reasoning and audience as
     * {@link #formatSameDayBookingMessage}. {@code locationAddress} only ever renders (and is only
     * ever populated by the caller) for an in-person consultation — an online one just says
     * "Online (phone call)" with no address line, mirroring the SMS's own online/in-person
     * {@code detailsClause} branch (see salonLandings' {@code notify_consultation_request_sms}).
     * {@code artistName} (2026-09-28 owner request: "хочу видеть на какого мастера была сделана
     * консультация") renders as "—" when unresolved rather than omitting the line, same convention
     * as every other optional field here.
     * {@code sourcePageUrl}/{@code sourcePageTitle}/{@code adCampaign} (2026-09-30 owner request:
     * managers should see which page the booking came from, to guess what the client wants): the
     * page line always renders ("—" if unknown), the ad line only when the visit came from an ad.
     * The heading no longer says "free" for the in-person one: that consultation is paid ($50).
     * Package-private for direct unit testing. */
    static String formatConsultationRequestMessage(ConsultationRequestNotification n, LeadAlertContext ctx) {
        return formatConsultationRequestMessage(n, ctx, null, null);
    }

    static String formatConsultationRequestMessage(ConsultationRequestNotification n, LeadAlertContext ctx,
                                                   String chatUrl, String leadUrl) {
        StringBuilder sb = new StringBuilder("🆕 <b>New consultation</b> · ");
        sb.append(n.online() ? "online call" : "in studio");
        sb.append('\n').append(whoLine(n.customerName(), n.phoneNumber()));
        sb.append("\n🕐 ").append(escapeHtml(formatCompactTime(n.startAt())));
        if (n.artistName() != null && !n.artistName().isBlank()) sb.append(" · ").append(escapeHtml(n.artistName().strip()));
        boolean hasAd = n.adCampaign() != null && !n.adCampaign().isBlank();
        boolean noOwner = ctx != null && ctx.state() != LeadAlertContext.State.UNKNOWN && ctx.owners().isEmpty();
        sb.append(tagsTail(ctx, hasAd ? "Ad: " + n.adCampaign() : null, noOwner ? "Owner: not assigned" : null));
        boolean hasTitle = n.sourcePageTitle() != null && !n.sourcePageTitle().isBlank();
        if (hasTitle) sb.append("\n📄 ").append(escapeHtml(n.sourcePageTitle().strip()));
        if (n.note() != null && !n.note().isBlank()) {
            String note = n.note().strip();
            sb.append("\n💬 ").append(escapeHtml(note.length() > 160 ? note.substring(0, 157) + "..." : note));
        }
        java.util.List<String> links = new java.util.ArrayList<>();
        if (chatUrl != null) links.add("<a href=\"" + escapeHtml(chatUrl) + "\">💬 Open chat</a>");
        if (leadUrl != null) links.add("<a href=\"" + escapeHtml(leadUrl) + "\">🧲 Open lead</a>");
        if (!links.isEmpty()) sb.append("\n\n").append(String.join("  ·  ", links));
        return sb.toString();
    }

    /** "Permanent Lips — https://…" when both are known, whichever one is known otherwise, "—" if
     * neither. Package-private for direct unit testing. */
    static String formatSourcePage(String title, String url) {
        boolean hasTitle = title != null && !title.isBlank();
        boolean hasUrl = url != null && !url.isBlank();
        if (hasTitle && hasUrl) return title.strip() + " — " + url.strip();
        if (hasUrl) return url.strip();
        if (hasTitle) return title.strip();
        return "—";
    }

    /** "45 min" under an hour, "3h" or "3h 20m" at/past one — matches how a person would actually
     * say it, not a raw minute count. Package-private for direct unit testing. */
    static String formatLeadTime(Duration d) {
        long totalMinutes = Math.max(0, d.toMinutes());
        if (totalMinutes < 60) return totalMinutes + " min";
        long hours = totalMinutes / 60;
        long mins = totalMinutes % 60;
        return mins == 0 ? hours + "h" : hours + "h " + mins + "m";
    }

    /** Package-private for direct unit testing, same convention as {@link #formatPreferredTime}. */
    String formatMessage(FourHandRequestNotification n) {
        StringBuilder sb = new StringBuilder();
        sb.append("🙌 New 4-Hand request (").append(n.source()).append(")\n");
        sb.append("Name: ").append(n.customerName()).append('\n');
        sb.append("Phone: ").append(n.phoneNumber()).append('\n');
        sb.append("Requested: ").append(n.requestedServices() == null ? "—" : n.requestedServices()).append('\n');
        sb.append("Preferred time: ").append(formatPreferredTime(n.preferredStartAt()));
        if (n.estimatedPrice() != null) {
            sb.append("\nEstimated price: ").append(formatEstimatedPrice(n.estimatedPrice()));
        }
        if (n.note() != null && !n.note().isBlank()) {
            sb.append("\nNote: ").append(n.note());
        }
        return sb.toString();
    }

    /** Whole-dollar display like the rest of the site's $299/$254 4-hand pricing — never has cents
     * in practice, but formats them if a future caller ever sends a fractional value. */
    private static String formatEstimatedPrice(double dollars) {
        return dollars == Math.floor(dollars) ? String.format("$%.0f", dollars) : String.format("$%.2f", dollars);
    }

    /** Best-effort — falls back to the raw value rather than fail the whole alert over a
     * malformed timestamp from a caller. Package-private for direct unit testing. */
    static String formatPreferredTime(String isoStartAt) {
        try {
            return PACIFIC_TIME_FORMATTER.format(Instant.parse(isoStartAt));
        } catch (Exception e) {
            return isoStartAt;
        }
    }

    /** Alerts a business's staff Telegram channel when {@code ProviderScheduleClosureAlertScheduler}
     * finds that a provider's own Square calendar lost one or more previously-open slots starting
     * less than a day out, with no real customer booking behind the gap — i.e. the provider (not a
     * customer) closed that time themselves, on short notice. Grouped into one alert per provider
     * per poll (a provider very often blocks their whole remaining day at once, not one slot at a
     * time — see the scheduler's own doc) rather than one message per slot. Business-scoped via
     * {@code businessId}, same pattern as {@link #sendSameDayBookingAlert}/
     * {@link #sendPaymentFailedAlert}. Never throws, same contract as every other send method
     * here. */
    public boolean sendProviderScheduleClosureAlert(Long businessId, String providerName, int slotCount,
                                                      Instant earliestSlotAt, Instant latestSlotAt) {
        TelegramNotificationConfig cfg = configService.get(businessId);
        String token = cfg.getBotToken();
        String chatId = cfg.getChatId();
        if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
            log.info("Provider-schedule-closure Telegram alert skipped — bot token or chat id not configured for business {}", businessId);
            return false;
        }

        String text = businessLabel(businessId) + formatProviderScheduleClosureMessage(providerName, slotCount, earliestSlotAt, latestSlotAt);
        try {
            Map<String, Object> reqBody = Map.of("chat_id", chatId, "text", text);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendMessage"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(reqBody)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("Provider-schedule-closure Telegram alert send failed: HTTP {} {}", res.statusCode(), res.body());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("Provider-schedule-closure Telegram alert send failed (caller unaffected): {}", e.getMessage());
            return false;
        }
    }

    /** English on top, Russian below a divider — same reasoning and audience as
     * {@link #formatSameDayBookingMessage}. A single slot reads as one time ("2:00 PM"); more than
     * one reads as a range ("2:00 PM – 6:00 PM") — a provider closing several consecutive slots at
     * once (very often their whole remaining day) reads as one clear window rather than a list.
     * Package-private for direct unit testing. */
    static String formatProviderScheduleClosureMessage(String providerName, int slotCount,
                                                          Instant earliestSlotAt, Instant latestSlotAt) {
        String when = slotCount <= 1 || earliestSlotAt.equals(latestSlotAt)
                ? PACIFIC_TIME_FORMATTER.format(earliestSlotAt)
                : PACIFIC_TIME_FORMATTER.format(earliestSlotAt) + " – " + PACIFIC_TIME_FORMATTER.format(latestSlotAt);

        String en = "📅 " + providerName + " closed " + slotCount + (slotCount == 1 ? " slot" : " slots")
                + " on their own calendar with less than a day's notice\n"
                + "🕐 " + when + "\n\n"
                + "Please check whether this was actually arranged in advance.";

        String ru = "📅 " + providerName + " закрыл(а) " + slotCount + (slotCount == 1 ? " слот" : " слотов")
                + " в своём календаре меньше чем за день\n"
                + "🕐 " + when + "\n\n"
                + "Пожалуйста, проверьте, было ли это действительно согласовано заранее.";

        return en + "\n\n—\n\n" + ru;
    }

    /** "📷 2 photos (below)" / "📎 1 attachment (video/mp4)"; null when the text had none. */
    static String attachmentLine(int attachmentCount, List<MessageAttachment> media) {
        int count = Math.max(attachmentCount, media == null ? 0 : media.size());
        if (count == 0) return null;
        List<MessageAttachment> list = media == null ? List.of() : media;
        long images = list.stream().filter(TelegramNotificationService::isImage).count();
        if (images == count) return "📷 " + count + (count == 1 ? " photo" : " photos") + " (below)";
        if (list.isEmpty()) return "📎 " + count + (count == 1 ? " attachment" : " attachments") + " (open the chat to see)";
        String types = list.stream().map(m -> m.getContentType() == null ? "file" : m.getContentType()).distinct()
                .reduce((a, b) -> a + ", " + b).orElse("file");
        return "📎 " + count + (count == 1 ? " attachment" : " attachments") + " (" + escapeHtml(types) + ", below)";
    }

    private static String extension(String contentType) {
        if (contentType == null || !contentType.contains("/")) return "bin";
        String e = contentType.substring(contentType.indexOf('/') + 1).replaceAll("[^a-z0-9]", "");
        return e.isEmpty() ? "bin" : e;
    }

    static boolean isImage(MessageAttachment m) {
        String t = m.getContentType();
        return t != null && t.toLowerCase().startsWith("image/") && m.getFileData() != null && m.getFileData().length > 0;
    }

    /** Telegram sendPhoto as multipart (our bytes, not a URL). At most 5 per text; never throws. */
    private void sendPhotos(String token, String chatId, List<MessageAttachment> media) {
        if (media == null) return;
        int sent = 0;
        for (MessageAttachment m : media) {
            if (sent >= 5 || m.getFileData() == null || m.getFileData().length == 0) continue;
            if (!isImage(m)) {
                sendDocument(token, chatId, m); // short MMS videos (3gpp/mp4) arrive as files
                sent++;
                continue;
            }
            try {
                String boundary = "----tg" + java.util.UUID.randomUUID();
                String ext = m.getContentType().substring("image/".length()).replaceAll("[^a-z0-9]", "");
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"chat_id\"\r\n\r\n" + chatId + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"photo." + (ext.isEmpty() ? "jpg" : ext)
                        + "\"\r\nContent-Type: " + m.getContentType() + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(m.getFileData());
                out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.telegram.org/bot" + token + "/sendPhoto"))
                        .timeout(Duration.ofSeconds(20))
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                        .build();
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (res.statusCode() < 200 || res.statusCode() >= 300) {
                    // e.g. HEIC or an oversized image Telegram refuses as a photo: retry as a document.
                    sendDocument(token, chatId, m);
                }
                sent++;
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                log.warn("Telegram photo send failed (alert already sent): {}", e.getMessage());
            }
        }
    }

    private void sendDocument(String token, String chatId, MessageAttachment m) {
        try {
            String boundary = "----tg" + java.util.UUID.randomUUID();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"chat_id\"\r\n\r\n" + chatId + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"document\"; filename=\"attachment." + extension(m.getContentType()) + "\"\r\nContent-Type: "
                    + m.getContentType() + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(m.getFileData());
            out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + token + "/sendDocument"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() < 200 || res.statusCode() >= 300) log.warn("Telegram document send failed: HTTP {} {}", res.statusCode(), res.body());
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Telegram document send failed: {}", e.getMessage());
        }
    }
}
