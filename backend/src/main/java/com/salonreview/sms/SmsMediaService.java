package com.salonreview.sms;

import com.salonreview.domain.MessageAttachment;
import com.salonreview.domain.TwilioSmsConfig;
import com.salonreview.repo.MessageAttachmentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * MMS photo attachments — storage (BYTEA, see V69/{@link MessageAttachment}) and inbound-webhook
 * ingestion. Outbound attachments are stored by {@link TwilioSmsService#sendManualWithMedia} using
 * the same {@link #store} method, ahead of the actual Twilio send — the reserve-then-finalize
 * pattern needs each media row's public URL to exist before Twilio can be asked to fetch it (same
 * reasoning as {@code CheckoutReviewReplyService}'s click-token reservation).
 */
@Service
public class SmsMediaService {

    private static final Logger log = LoggerFactory.getLogger(SmsMediaService.class);

    private final MessageAttachmentRepository repository;
    private final TwilioSmsConfigService configService;
    private final TwilioSmsClient client;
    private final String publicBaseUrl;

    public SmsMediaService(MessageAttachmentRepository repository, TwilioSmsConfigService configService,
                           TwilioSmsClient client, @Value("${app.public-base-url}") String publicBaseUrl) {
        this.repository = repository;
        this.configService = configService;
        this.client = client;
        this.publicBaseUrl = publicBaseUrl;
    }

    public record MediaInfo(String url, String contentType) {}

    /** A fresh {@link ClickTokens#generate()} candidate, re-rolled on the rare chance of a
     * collision — same convention as {@code SmsMessageLogService#generateUniqueClickToken}. */
    private String generateUniqueAccessToken() {
        for (int attempt = 0; attempt < 20; attempt++) {
            String candidate = ClickTokens.generate();
            if (!repository.existsByAccessToken(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Could not generate a unique media access token after 20 attempts");
    }

    public MessageAttachment store(Long smsMessageId, String contentType, byte[] fileData) {
        return repository.save(MessageAttachment.builder()
                .smsMessageId(smsMessageId)
                .contentType(contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType)
                .fileData(fileData)
                .accessToken(generateUniqueAccessToken())
                .build());
    }

    public Optional<MessageAttachment> get(String accessToken) {
        // Email files live in the same table and must never be reachable without a session.
        return repository.findByAccessToken(accessToken).filter(m -> m.getSmsMessageId() != null);
    }

    public String publicUrl(MessageAttachment media) {
        return publicBaseUrl + "/api/public/sms-media/" + media.getAccessToken();
    }

    /** Batch form for a loaded thread page — one query for every message row, not one per
     * message, same pattern as {@code SmsMessageLogService#phoneNumbersWithClickedLinkTarget}. */
    public Map<Long, List<MediaInfo>> mediaForMessages(Collection<Long> smsMessageIds) {
        if (smsMessageIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<MediaInfo>> result = new LinkedHashMap<>();
        for (MessageAttachment m : repository.findBySmsMessageIdIn(smsMessageIds)) {
            result.computeIfAbsent(m.getSmsMessageId(), k -> new ArrayList<>()).add(new MediaInfo(publicUrl(m), m.getContentType()));
        }
        return result;
    }

    /** Downloads and stores every attachment on Twilio's inbound webhook payload ({@code NumMedia}/
     * {@code MediaUrl{n}}/{@code MediaContentType{n}}) — best-effort per attachment: one failed
     * fetch doesn't lose the others, and nothing here ever throws back into the caller (see
     * {@code TwilioInboundSmsController}, which already logs the message row unconditionally
     * before this runs — a photo that fails to download still leaves the text/thread intact). */
    public List<MessageAttachment> ingestInboundMedia(long smsMessageId, Map<String, String> params) {
        return ingestInboundMedia(null, smsMessageId, params);
    }

    /** Same, with the Twilio credentials of the business the text was sent to (2026-10-05: AK PMU
     * asks clients for photos in its consultation confirmation; its number may not always share
     * the legacy business's Twilio account). {@code businessId} null = legacy business. */
    public List<MessageAttachment> ingestInboundMedia(Long businessId, long smsMessageId, Map<String, String> params) {
        List<MessageAttachment> stored = new java.util.ArrayList<>();
        int numMedia = parseNumMedia(params.get("NumMedia"));
        if (numMedia == 0) {
            return stored;
        }
        TwilioSmsConfig config = businessId != null ? configService.get(businessId) : configService.getForAutomation();
        if (!config.isConfigured()) {
            log.warn("Inbound MMS with {} attachment(s) on message {} skipped — Twilio credentials not configured",
                    numMedia, smsMessageId);
            return stored;
        }
        for (int i = 0; i < numMedia; i++) {
            String mediaUrl = params.get("MediaUrl" + i);
            if (mediaUrl == null || mediaUrl.isBlank()) {
                continue;
            }
            String contentType = params.get("MediaContentType" + i);
            try {
                byte[] data = client.fetchMedia(config, mediaUrl);
                stored.add(store(smsMessageId, contentType, data));
            } catch (Exception e) {
                log.warn("Failed to fetch inbound MMS attachment {} for message {}: {}", i, smsMessageId, e.getMessage());
            }
        }
        return stored;
    }

    /** NumMedia from Twilio's inbound webhook (0 when absent): how many attachments the customer
     * sent, even when downloading one of them failed. */
    public static int attachmentCount(Map<String, String> params) {
        return parseNumMedia(params.get("NumMedia"));
    }

    private static int parseNumMedia(String raw) {
        try {
            return raw == null ? 0 : Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
