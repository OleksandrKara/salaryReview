package com.salonreview.sms;

import com.salonreview.domain.Business;
import com.salonreview.domain.SmsMessage;
import com.salonreview.domain.MessageAttachment;
import com.salonreview.domain.TwilioSmsConfig;
import com.salonreview.repo.BlockedNumberRepository;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.util.PhoneNumbers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Sends a registered SMS template on behalf of mani/akluxnails-home, which never see the Twilio
 * credentials themselves (see {@code InternalNotificationController}). Never throws — a missing
 * template, missing consent, unset credentials, or a Twilio-side failure all resolve to
 * {@code sent: false} with a reason, matching {@code TelegramNotificationService}'s contract.
 */
@Service
public class TwilioSmsService {

    private static final Logger log = LoggerFactory.getLogger(TwilioSmsService.class);

    public record SmsSendResult(boolean sent, String reason, String detail) {
        public SmsSendResult(boolean sent, String reason) {
            this(sent, reason, null);
        }

        static SmsSendResult ok() {
            return new SmsSendResult(true, null);
        }

        static SmsSendResult skipped(String reason) {
            return new SmsSendResult(false, reason);
        }

        static SmsSendResult failed(Exception e) {
            return new SmsSendResult(false, "send_failed", SmsMessageLogService.describeError(SmsMessageLogService.errorCodeOf(e)));
        }
    }

    private final SmsMessageTemplateService templateService;
    private final TwilioSmsConfigService configService;
    private final SmsConsentRepository consentRepository;
    private final SmsAutomationService automationService;
    private final SmsMessageLogService messageLogService;
    private final TwilioSmsClient client;
    private final BlockedNumberRepository blockedNumberRepository;
    private final SmsMediaService mediaService;
    private final BusinessRepository businessRepository;

    public TwilioSmsService(SmsMessageTemplateService templateService, TwilioSmsConfigService configService,
                            SmsConsentRepository consentRepository, SmsAutomationService automationService,
                            SmsMessageLogService messageLogService, TwilioSmsClient client,
                            BlockedNumberRepository blockedNumberRepository, SmsMediaService mediaService,
                            BusinessRepository businessRepository) {
        this.templateService = templateService;
        this.configService = configService;
        this.consentRepository = consentRepository;
        this.automationService = automationService;
        this.messageLogService = messageLogService;
        this.client = client;
        this.blockedNumberRepository = blockedNumberRepository;
        this.mediaService = mediaService;
        this.businessRepository = businessRepository;
    }

    /** True if a manager has blocked this number from the conversation view (see V61) — checked
     * first in both {@link #sendTemplated} and {@link #sendManual} so a block silences every
     * outbound SMS, automated or manual, from this one place rather than needing a special case
     * in each automation. */
    private boolean isBlocked(String phoneNumber) {
        return blockedNumberRepository.existsById(PhoneNumbers.normalize(phoneNumber));
    }

    public SmsSendResult sendTemplated(Long businessId, String templateKey, String phoneNumber, Map<String, String> variables) {
        SmsMessageTemplateCatalog.TemplateDefault template = templateService.describe(templateKey);
        if (template == null) {
            // Nothing to render and no automationKey to attribute this to — logged as a bare
            // attempt so it's still visible in the activity view, matching every other outcome.
            messageLogService.logOutbound(businessId, templateKey, null, phoneNumber, "", false, "unknown_template", null);
            return SmsSendResult.skipped("unknown_template");
        }

        TwilioSmsConfig config = configService.get(businessId);
        Map<String, String> renderVars = new java.util.HashMap<>(variables == null ? Map.of() : variables);
        // Every catalog template may reference {{sender}}/{{businessName}} — resolved once here so
        // callers don't each need to fetch TwilioSmsConfig/Business just to pass them through.
        // Last line of defence for every caller (including the internal API): a placeholder name never reaches a greeting.
        renderVars.computeIfPresent("name", (k, v) -> com.salonreview.util.Names.isPlaceholder(v) ? "there" : v);
        renderVars.putIfAbsent("sender", config.getSenderName());
        Business business = businessRepository.findById(businessId).orElse(null);
        renderVars.putIfAbsent("businessName", business == null ? "" : business.getName());
        String body = templateService.render(businessId, templateKey, phoneNumber, renderVars);
        String automationKey = template.automationKey();

        if (body != null && body.length() > MAX_BODY_CHARS) {
            log.warn("SMS template '{}' rejected: rendered body is {} chars, limit {}", templateKey, body.length(), MAX_BODY_CHARS);
            messageLogService.logOutbound(businessId, templateKey, automationKey, phoneNumber, body, false, "too_long", null);
            return SmsSendResult.skipped("too_long");
        }

        if (isBlocked(phoneNumber)) {
            log.info("SMS template '{}' skipped — number is blocked", templateKey);
            messageLogService.logOutbound(businessId, templateKey, automationKey, phoneNumber, body, false, "blocked", null);
            return SmsSendResult.skipped("blocked");
        }

        if (!automationService.isEnabled(businessId, automationKey)) {
            log.info("SMS template '{}' skipped — automation '{}' is disabled", templateKey, automationKey);
            messageLogService.logOutbound(businessId, templateKey, automationKey, phoneNumber, body, false, "automation_disabled", null);
            return SmsSendResult.skipped("automation_disabled");
        }

        if (template.messageClass() == SmsMessageClass.MARKETING && !consentRepository.hasMarketingConsent(phoneNumber)) {
            log.info("SMS template '{}' skipped — no marketing consent for this contact", templateKey);
            messageLogService.logOutbound(businessId, templateKey, automationKey, phoneNumber, body, false, "no_consent", null);
            return SmsSendResult.skipped("no_consent");
        }

        if (!config.isConfigured()) {
            log.info("SMS template '{}' skipped — Twilio credentials not configured", templateKey);
            messageLogService.logOutbound(businessId, templateKey, automationKey, phoneNumber, body, false, "not_configured", null);
            return SmsSendResult.skipped("not_configured");
        }

        try {
            String twilioMessageSid = client.send(config, phoneNumber, body);
            messageLogService.logOutbound(businessId, templateKey, automationKey, phoneNumber, body, true, null, twilioMessageSid);
            return SmsSendResult.ok();
        } catch (Exception e) {
            log.warn("SMS template '{}' send failed (caller unaffected): {}", templateKey, e.getMessage());
            messageLogService.logOutboundFailure(businessId, templateKey, automationKey, phoneNumber, body, null, e);
            return SmsSendResult.failed(e);
        }
    }

    /** A human-typed reply from a manager/owner, bypassing templates and automation/consent
     * gating entirely — see openspec/changes/lead-followup-and-manager-inbox design.md D9. A
     * manager replying to a customer who just texted the salon is a direct conversational reply,
     * not a marketing send, so it's sendable regardless of {@code sms_marketing_consent}. */
    /** Twilio rejects bodies over 1600 characters (error 21617). */
    public static final int MAX_BODY_CHARS = 1600;
    /** Twilio accepts at most 5 MB of media per message. */
    public static final long MAX_MEDIA_BYTES = 5L * 1024 * 1024;
    private static final java.time.Duration DUPLICATE_WINDOW = java.time.Duration.ofSeconds(30);

    /** Pre-send checks that need no Twilio call, shared by every human-typed send. Returns the
     * rejection reason or null. Landlines cannot be known up front; Twilio reports them after
     * the send (21614 / 30006) and that lands on the row and the failed list. */
    static String preSendRejection(String phoneNumber, String body, boolean hasMedia) {
        String text = body == null ? "" : body;
        if (text.length() > MAX_BODY_CHARS) return "too_long";
        if (text.isBlank() && !hasMedia) return "empty";
        String digits = phoneNumber == null ? "" : phoneNumber.replaceAll("\\D", "");
        if (digits.length() < 10 || digits.length() > 15) return "invalid_phone";
        // Our texting numbers are US toll-free numbers: they only reach US and Canada (+1). Twilio refuses anything else
        // (error 21408), so the text is not attempted at all and the staff is told to use another channel.
        if (!isNorthAmerican(digits)) return "unsupported_region";
        return null;
    }

    /** US/Canada numbers: ten digits, or eleven starting with the country code 1. */
    static boolean isNorthAmerican(String digits) {
        return digits.length() == 10 || (digits.length() == 11 && digits.startsWith("1"));
    }

    public SmsSendResult sendManual(Long businessId, String phoneNumber, String body, Long sentByUserId) {
        String rejection = preSendRejection(phoneNumber, body, false);
        if (rejection != null) {
            log.info("Manual reply rejected before send: {}", rejection);
            return SmsSendResult.skipped(rejection);
        }
        if (body != null && body.length() > MAX_BODY_CHARS) {
            log.info("Manual reply rejected: body is {} chars, limit {}", body.length(), MAX_BODY_CHARS);
            return SmsSendResult.skipped("too_long");
        }
        if (isBlocked(phoneNumber)) {
            log.info("Manual reply skipped — number is blocked");
            messageLogService.logOutbound(businessId, null, null, phoneNumber, body, false, "blocked", null, sentByUserId);
            return SmsSendResult.skipped("blocked");
        }

        TwilioSmsConfig config = configService.get(businessId);
        if (!config.isConfigured()) {
            log.info("Manual reply skipped — Twilio credentials not configured");
            messageLogService.logOutbound(businessId, null, null, phoneNumber, body, false, "not_configured", null, sentByUserId);
            return SmsSendResult.skipped("not_configured");
        }

        if (messageLogService.wasSentRecently(businessId, phoneNumber, body, DUPLICATE_WINDOW)) {
            log.info("Manual reply skipped, identical text was sent to this number in the last 30s");
            return SmsSendResult.skipped("duplicate_recent");
        }

        try {
            String twilioMessageSid = client.send(config, phoneNumber, body);
            messageLogService.logOutbound(businessId, null, null, phoneNumber, body, true, null, twilioMessageSid, sentByUserId);
            return SmsSendResult.ok();
        } catch (Exception e) {
            log.warn("Manual reply send failed (caller unaffected): {}", e.getMessage());
            messageLogService.logOutboundFailure(businessId, null, null, phoneNumber, body, sentByUserId, e);
            return SmsSendResult.failed(e);
        }
    }

    public SmsSendResult sendManual(Long businessId, String phoneNumber, String body) {
        return sendManual(businessId, phoneNumber, body, null);
    }

    /** Same as {@link #sendManual}, with one or more photo attachments — a manager sending an MMS
     * reply. Reserve-then-finalize (same pattern as {@code CheckoutReviewReplyService}'s click-token
     * reservation): the {@code sms_message} row must exist with a real id before each attachment's
     * public {@code /api/public/sms-media/{token}} URL can be constructed and handed to Twilio, so
     * the row is saved first (status {@code NOT_SENT}/"pending"), then updated once the send outcome
     * is known. {@code files} is never empty — a caller with no photos should use {@link #sendManual}
     * instead. */
    public SmsSendResult sendManualWithMedia(Long businessId, String phoneNumber, String body, List<MultipartFile> files) throws IOException {
        return sendManualWithMedia(businessId, phoneNumber, body, files, null);
    }

    public SmsSendResult sendManualWithMedia(Long businessId, String phoneNumber, String body, List<MultipartFile> files, Long sentByUserId) throws IOException {
        String safeBody = body == null ? "" : body;
        String rejection = preSendRejection(phoneNumber, safeBody, files != null && !files.isEmpty());
        if (rejection != null) {
            return SmsSendResult.skipped(rejection);
        }
        if (files != null && files.stream().anyMatch(f -> f.getSize() > MAX_MEDIA_BYTES)) {
            return SmsSendResult.skipped("media_too_large");
        }
        if (isBlocked(phoneNumber)) {
            log.info("Manual MMS reply skipped — number is blocked");
            messageLogService.logOutbound(businessId, null, null, phoneNumber, safeBody, false, "blocked", null, sentByUserId);
            return SmsSendResult.skipped("blocked");
        }

        TwilioSmsConfig config = configService.get(businessId);
        if (!config.isConfigured()) {
            log.info("Manual MMS reply skipped — Twilio credentials not configured");
            messageLogService.logOutbound(businessId, null, null, phoneNumber, safeBody, false, "not_configured", null, sentByUserId);
            return SmsSendResult.skipped("not_configured");
        }

        if (!safeBody.isBlank() && messageLogService.wasSentRecently(businessId, phoneNumber, safeBody, DUPLICATE_WINDOW)) {
            return SmsSendResult.skipped("duplicate_recent");
        }

        SmsMessage reserved = messageLogService.logOutbound(businessId, null, null, phoneNumber, safeBody, false, "pending", null, sentByUserId);
        List<String> mediaUrls = new ArrayList<>();
        for (MultipartFile file : files) {
            MessageAttachment media = mediaService.store(reserved.getId(), file.getContentType(), file.getBytes());
            mediaUrls.add(mediaService.publicUrl(media));
        }

        try {
            String twilioMessageSid = client.send(config, phoneNumber, safeBody, mediaUrls);
            reserved.setStatus("SENT");
            reserved.setReason(null);
            reserved.setTwilioMessageSid(twilioMessageSid);
            messageLogService.save(reserved);
            return SmsSendResult.ok();
        } catch (Exception e) {
            log.warn("Manual MMS reply send failed (caller unaffected): {}", e.getMessage());
            messageLogService.recordSendFailure(reserved, e);
            return SmsSendResult.failed(e);
        }
    }
}
