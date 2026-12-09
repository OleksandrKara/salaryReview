package com.salonreview.sms;

import com.salonreview.domain.SmsMessage;
import com.salonreview.repo.SmsMessageRepository;
import com.salonreview.util.PhoneNumbers;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The full SMS activity log — every outbound send attempt (sent or not) and every inbound
 * message, regardless of whether it belongs to an automation (see V52, design.md D9). Backs the
 * {@code /owner/automations} hub's inbox/activity view.
 *
 * <p>Every write here normalizes phoneNumber to E.164 ({@link PhoneNumbers#normalize}) — the same
 * customer's number otherwise arrives in different shapes depending on the caller (Twilio's own
 * inbound webhook vs. Square's {@code Customer.phoneNumber()}), which used to silently split one
 * customer's texts into two "different" conversations on the Messages page.
 */
@Service
public class SmsMessageLogService {

    /** Twilio's most common SMS error codes, translated to plain language for the manager
     * conversation view — see https://www.twilio.com/docs/api/errors. Anything not in this map
     * falls back to a generic "Delivery error (code N)" rather than failing or showing nothing. */
    private static final Map<String, String> DELIVERY_ERROR_MESSAGES = Map.ofEntries(
            Map.entry("30003", "Phone unreachable (turned off or out of coverage)"),
            Map.entry("30004", "Blocked by carrier"),
            Map.entry("30005", "Unknown or inactive number"),
            Map.entry("30006", "Landline or unreachable carrier"),
            Map.entry("30007", "Filtered as spam by carrier"),
            Map.entry("30008", "Unknown error from carrier"),
            Map.entry("30034", "Number/campaign not registered with carriers (A2P 10DLC)"),
            Map.entry("30032", "Toll-free number not verified yet"),
            Map.entry("30009", "Missing message segment"),
            Map.entry("30010", "Message price exceeds max price"),
            Map.entry("21211", "Invalid phone number"),
            Map.entry("21214", "Phone number cannot receive SMS"),
            Map.entry("21408", "Region not enabled for this account"),
            Map.entry("21606", "Sending number cannot send SMS"),
            Map.entry("21610", "Recipient has opted out (replied STOP)"),
            Map.entry("21611", "Sending number queue is full"),
            Map.entry("21612", "Twilio cannot route to this number"),
            Map.entry("21614", "Not a mobile number (landline)"),
            Map.entry("21617", "Message is longer than 1600 characters"),
            Map.entry("21618", "Message body is empty"),
            Map.entry("20003", "Twilio authentication failed (check credentials)"),
            Map.entry("20429", "Twilio rate limit, too many requests"),
            Map.entry("timeout", "Twilio did not answer in time, delivery unknown"),
            Map.entry("network", "Could not reach Twilio, delivery unknown")
    );

    public static String describeError(String code) {
        if (code == null) return null;
        return DELIVERY_ERROR_MESSAGES.getOrDefault(code, "Delivery error (code " + code + ")");
    }

    /** Twilio's own error code from a failed send, or "unknown" for anything that is not a
     * {@link TwilioSendException}. */
    public static String errorCodeOf(Exception e) {
        if (e instanceof TwilioSendException t && t.twilioCode() != null) return t.twilioCode();
        return "unknown";
    }

    /** Subset of {@link #DELIVERY_ERROR_MESSAGES} that means "this customer doesn't want our
     * texts" — carrier-side spam filtering or an explicit STOP opt-out — as opposed to a merely
     * technical failure (bad number, unreachable carrier, etc.). Backs the conversation list's
     * spam-flag icon, see {@link #phoneNumbersFlaggedAsSpam}. */
    private static final java.util.Set<String> SPAM_ERROR_CODES = java.util.Set.of("30007", "21610");

    private final SmsMessageRepository repository;
    private final SmsEventBroadcaster events;

    public SmsMessageLogService(SmsMessageRepository repository, SmsEventBroadcaster events) {
        this.repository = repository;
        this.events = events;
    }

    private SmsFailureAlertService failureAlerts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFailureAlerts(SmsFailureAlertService failureAlerts) {
        this.failureAlerts = failureAlerts;
    }

    private com.salonreview.email.EmailStore emails;

    /** Setter so tests that build this service directly stay unchanged; with it, the inbox counts both channels. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEmails(com.salonreview.email.EmailStore emails) {
        this.emails = emails;
    }

    /** Logs a send that Twilio rejected or that never got an answer, keeping the real error code
     * on the row (delivery_status "failed") instead of a bare "send_failed". */
    public SmsMessage logOutboundFailure(Long businessId, String templateKey, String automationKey, String phoneNumber,
                                          String body, Long sentByUserId, Exception cause) {
        SmsMessage saved = logOutbound(businessId, templateKey, automationKey, phoneNumber, body, false, "send_failed", null, sentByUserId);
        return recordSendFailure(saved, cause);
    }

    /** Marks an already-saved row as a failed send with the error code and alerts the owner.
     * Manual sends skip the alert: the manager sees the error on screen at that moment. */
    public SmsMessage recordSendFailure(SmsMessage m, Exception cause) {
        String code = errorCodeOf(cause);
        m.setStatus("NOT_SENT");
        m.setReason("send_failed");
        m.setDeliveryStatus("failed");
        m.setDeliveryErrorCode(code);
        m.setDeliveryErrorMessage(describeError(code));
        m.setDeliveryUpdatedAt(Instant.now());
        SmsMessage saved = repository.save(m);
        events.broadcast(saved.getPhoneNumber());
        if (saved.getSentByUserId() == null && failureAlerts != null) {
            failureAlerts.alert(saved, code, describeError(code), "send failed");
        }
        return saved;
    }

    public SmsMessage logOutbound(Long businessId, String templateKey, String automationKey, String phoneNumber,
                                   String body, boolean sent, String reason, String twilioMessageSid) {
        return logOutbound(businessId, templateKey, automationKey, phoneNumber, body, sent, reason, twilioMessageSid, null);
    }

    public SmsMessage logOutbound(Long businessId, String templateKey, String automationKey, String phoneNumber,
                                   String body, boolean sent, String reason, String twilioMessageSid, Long sentByUserId) {
        SmsMessage saved = repository.save(SmsMessage.builder()
                .businessId(businessId)
                .direction("OUTBOUND")
                .automationKey(automationKey)
                .phoneNumber(PhoneNumbers.normalize(phoneNumber))
                .templateKey(templateKey)
                .body(body)
                .twilioMessageSid(twilioMessageSid)
                .status(sent ? "SENT" : "NOT_SENT")
                .reason(reason)
                .sentByUserId(sentByUserId)
                .build());
        events.broadcast(saved.getPhoneNumber());
        return saved;
    }

    public record FailedMessage(long id, String phoneNumber, String body, Instant createdAt, String errorCode,
                                String errorMessage, String source, boolean resolved) {}

    /** Outbound messages that did not reach the client in the last {@code days} days. {@code resolved}
     * means a later message to or from the same number went through, so the client was reached
     * anyway. */
    public List<FailedMessage> failedOutbound(Long businessId, int days) {
        Instant since = Instant.now().minus(java.time.Duration.ofDays(days));
        return repository.findFailedOutbound(businessId, since, org.springframework.data.domain.PageRequest.of(0, 100)).stream()
                .map(m -> new FailedMessage(m.getId(), m.getPhoneNumber(), m.getBody(), m.getCreatedAt(),
                        m.getDeliveryErrorCode(), m.getDeliveryErrorMessage() != null ? m.getDeliveryErrorMessage()
                                : describeError(m.getDeliveryErrorCode()),
                        m.getSentByUserId() != null ? "manual" : (m.getAutomationKey() != null ? m.getAutomationKey()
                                : (m.getTemplateKey() != null ? m.getTemplateKey() : "other")),
                        repository.existsByBusinessIdAndPhoneNumberAndStatusInAndCreatedAtAfter(
                                businessId, m.getPhoneNumber(), List.of("SENT", "RECEIVED"), m.getCreatedAt())))
                .toList();
    }

    /** True if the exact same text was already SENT to this number within the window, used to stop
     * a double click or re-press of Send from texting the client twice. */
    public boolean wasSentRecently(Long businessId, String phoneNumber, String body, java.time.Duration window) {
        return repository.existsByBusinessIdAndPhoneNumberAndDirectionAndStatusAndBodyAndCreatedAtAfter(
                businessId, PhoneNumbers.normalize(phoneNumber), "OUTBOUND", "SENT", body, Instant.now().minus(window));
    }

    /** {@code linkTarget}/{@code clickToken} are set when this outbound message contains a
     * click-tracked {@code /r/{clickToken}} short link (see {@code ShortLinkController}) — both
     * {@code null} for messages with no link. */
    public SmsMessage logOutboundWithLink(Long businessId, String templateKey, String automationKey,
                                           String phoneNumber, String body, boolean sent, String reason,
                                           String twilioMessageSid, String linkTarget, String clickToken) {
        SmsMessage saved = repository.save(SmsMessage.builder()
                .businessId(businessId)
                .direction("OUTBOUND")
                .automationKey(automationKey)
                .phoneNumber(PhoneNumbers.normalize(phoneNumber))
                .templateKey(templateKey)
                .body(body)
                .twilioMessageSid(twilioMessageSid)
                .status(sent ? "SENT" : "NOT_SENT")
                .reason(reason)
                .linkTarget(linkTarget)
                .clickToken(clickToken)
                .build());
        events.broadcast(saved.getPhoneNumber());
        return saved;
    }

    /** Logged unconditionally, independent of whether the message matches a pending automation
     * flow — an unmatched text still needs to be visible (see design.md D9). {@code businessId} is
     * resolved by the caller (a public webhook with no session — see {@code TwilioInboundSmsController})
     * via {@code BusinessRepository#legacySmsBusiness()}, same interim stopgap as every other
     * background/webhook SMS call site until real per-business routing exists. */
    public SmsMessage logInbound(Long businessId, String phoneNumber, String body, String automationKey) {
        SmsMessage saved = repository.save(SmsMessage.builder()
                .businessId(businessId)
                .direction("INBOUND")
                .automationKey(automationKey)
                .phoneNumber(PhoneNumbers.normalize(phoneNumber))
                .body(body)
                .status("RECEIVED")
                .build());
        events.broadcast(saved.getPhoneNumber());
        return saved;
    }

    @Transactional
    public void markTelegramAlerted(Long messageId) {
        repository.markTelegramAlerted(messageId, java.time.Instant.now());
    }

    /** Used by {@link CheckoutReviewReplyService} to finalize a reserved placeholder row once the
     * real body (containing that row's own short link) and send outcome are known. The row already
     * carries its own {@code businessId} (set when it was first reserved), so this doesn't need one
     * as a parameter. */
    public SmsMessage save(SmsMessage message) {
        SmsMessage saved = repository.save(message);
        events.broadcast(saved.getPhoneNumber());
        return saved;
    }

    /** A fresh {@link ClickTokens#generate()} candidate, re-rolled if it happens to collide with
     * one already in use (see design.md D6) — keeping the token itself short (5 chars) is only
     * safe because collisions are handled here rather than avoided by padding the length. Never
     * expected to need more than one attempt in practice. Not business-scoped: the token must be
     * globally unique across every business sharing this table. */
    String generateUniqueClickToken() {
        for (int attempt = 0; attempt < 20; attempt++) {
            String candidate = ClickTokens.generate();
            if (!repository.existsByClickToken(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Could not generate a unique click token after 20 attempts");
    }

    public Page<SmsMessage> search(Long businessId, String phoneNumber, String direction, String automationKey,
                                    Pageable pageable) {
        return repository.search(businessId, phoneNumber == null ? null : PhoneNumbers.normalize(phoneNumber),
                direction, automationKey, pageable);
    }

    /** One hit per phone number that matches, most-recent-match-first for a body-content match
     * (name/phone matches carry no meaningful snippet — the row's own name/phone already shows why
     * it matched, see {@link SmsMessageRepository#findPhoneNumbersMatchingNameOrDigits}'s own doc).
     * Backs the manager conversation view's search box — the client merges any hit for a phone
     * number it doesn't already have loaded (see the frontend's own doc on why: a business with
     * hundreds of conversations can't just bulk-load every page to filter client-side, found live
     * 2026-08-27/28). */
    public record ConversationSearchHit(String phoneNumber, String snippet, String direction, Instant matchedAt) {}

    public List<ConversationSearchHit> searchConversations(Long businessId, String q) {
        if (q == null || q.isBlank()) {
            return List.of();
        }
        String trimmed = q.trim();
        List<SmsMessage> matches = repository.searchByBodyContaining(businessId, trimmed, PageRequest.of(0, 300));
        LinkedHashMap<String, ConversationSearchHit> byPhone = new LinkedHashMap<>();
        for (SmsMessage m : matches) {
            byPhone.putIfAbsent(m.getPhoneNumber(),
                    new ConversationSearchHit(m.getPhoneNumber(), m.getBody(), m.getDirection(), m.getCreatedAt()));
        }
        String digits = trimmed.replaceAll("\\D", "");
        for (String phoneNumber : repository.findPhoneNumbersMatchingNameOrDigits(businessId, trimmed, digits)) {
            byPhone.putIfAbsent(phoneNumber, new ConversationSearchHit(phoneNumber, "", "OUTBOUND", Instant.EPOCH));
        }
        if (emails != null) {
            for (var h : emails.search(businessId, trimmed)) {
                byPhone.putIfAbsent(h.key(), new ConversationSearchHit(h.key(), h.snippet(), h.direction(), h.at()));
            }
        }
        return new ArrayList<>(byPhone.values());
    }

    /** Cursor-paginated conversation list for the manager view — see
     * {@link SmsMessageRepository#conversationSummariesPage} for why cursor, not offset. */
    public java.util.List<SmsMessageRepository.ConversationSummaryProjection> conversationsPage(
            Long businessId, Instant cursor, int limit) {
        return conversationsPage(businessId, cursor, limit, false);
    }

    /** {@code unreadOnly}: only conversations with at least one unread inbound message (the
     * Messages page's "Unread" filter, owner request 2026-10-13). */
    public java.util.List<SmsMessageRepository.ConversationSummaryProjection> conversationsPage(
            Long businessId, Instant cursor, int limit, boolean unreadOnly) {
        return repository.conversationSummariesPage(businessId, cursor, limit, unreadOnly);
    }

    /** Single-conversation form of {@link #conversationsPage}, for one phone number. */
    public Optional<SmsMessageRepository.ConversationSummaryProjection> conversationSummary(
            Long businessId, String phoneNumber) {
        return repository.conversationSummaryForPhone(businessId, PhoneNumbers.normalize(phoneNumber));
    }

    /** Full chronological thread for one phone number. */
    public java.util.List<SmsMessage> thread(Long businessId, String phoneNumber) {
        return repository.findByBusinessIdAndPhoneNumberOrderByCreatedAtAsc(businessId, PhoneNumbers.normalize(phoneNumber));
    }

    /** Whether this phone number has ever actually clicked a click-tracked link sent to the given
     * {@code linkTarget} — see {@link com.salonreview.repo.SmsMessageRepository#existsByBusinessIdAndPhoneNumberAndLinkTargetAndClickedAtIsNotNull}. */
    public boolean hasClickedLinkTarget(Long businessId, String phoneNumber, String linkTarget) {
        return repository.existsByBusinessIdAndPhoneNumberAndLinkTargetAndClickedAtIsNotNull(
                businessId, PhoneNumbers.normalize(phoneNumber), linkTarget);
    }

    /** Batch form of {@link #hasClickedLinkTarget} — one query for every phone number on the
     * manager conversation view's list page, not one per row. {@code phoneNumbers} must already be
     * E.164-normalized (the caller already has them in that form from the conversation summaries
     * this backs). */
    public java.util.Set<String> phoneNumbersWithClickedLinkTarget(Long businessId,
            java.util.Collection<String> phoneNumbers, String linkTarget) {
        return new java.util.HashSet<>(repository.findPhoneNumbersWithClickedLinkTarget(businessId, phoneNumbers, linkTarget));
    }

    /** Batch form of "has any outbound message to this number ever come back flagged as spam or
     * opted-out" ({@link #SPAM_ERROR_CODES}) — same one-query-for-the-whole-list-page pattern as
     * {@link #phoneNumbersWithClickedLinkTarget}. Backs the conversation list's spam-flag icon —
     * the full reason and date are already visible on the individual message bubble
     * ("Not delivered — ..."), this is just the quick-glance version. */
    public java.util.Set<String> phoneNumbersFlaggedAsSpam(Long businessId, java.util.Collection<String> phoneNumbers) {
        return new java.util.HashSet<>(repository.findPhoneNumbersWithDeliveryErrorCode(businessId, phoneNumbers, SPAM_ERROR_CODES));
    }

    /** Whether this phone number has ever left a low-rating reply to the checkout-review-request
     * automation — see {@link com.salonreview.repo.SmsMessageRepository#existsByBusinessIdAndPhoneNumberAndNegativeFeedbackAtIsNotNull}.
     * Used by {@code SameDayRebookingScheduler} to permanently exclude them from the win-back nudge. */
    public boolean hasNegativeFeedback(Long businessId, String phoneNumber) {
        return repository.existsByBusinessIdAndPhoneNumberAndNegativeFeedbackAtIsNotNull(businessId, PhoneNumbers.normalize(phoneNumber));
    }

    /** True if this number clicked the Google or Yelp review link (only ever sent after a 4-5 star
     * reply to the checkout rating text) within [from, to]. */
    public boolean clickedReviewLinkBetween(Long businessId, String phoneNumber, Instant from, Instant to) {
        return repository.existsByBusinessIdAndPhoneNumberAndLinkTargetInAndClickedAtBetween(
                businessId, PhoneNumbers.normalize(phoneNumber),
                java.util.List.of(CheckoutReviewLinks.GOOGLE_REVIEW_TARGET, CheckoutReviewLinks.YELP_REVIEW_TARGET), from, to);
    }

    /** Best-effort automation attribution for an inbound reply that doesn't match a pending
     * {@link com.salonreview.domain.SmsReplyFlow} (i.e. every automation except
     * {@code checkout_review_request}) — the automation key of this phone number's single most
     * recent outbound message, or {@code null} if there isn't one or it was a manual (non-
     * automated) send, only if it went out within the last 24 hours. Used by {@code TwilioInboundSmsController} so a reply to, say, the
     * repeat-customer win-back nudge shows up as a "reply" for that automation on the owner's
     * automations panel instead of silently going untracked. */
    public String mostRecentAutomationKey(Long businessId, String phoneNumber) {
        return repository.findFirstByBusinessIdAndPhoneNumberAndDirectionOrderByCreatedAtDesc(
                        businessId, PhoneNumbers.normalize(phoneNumber), "OUTBOUND")
                .filter(m -> m.getCreatedAt() != null
                        && m.getCreatedAt().isAfter(Instant.now().minus(com.salonreview.metrics.ResponseTimes.AUTOMATION_ANSWER_WINDOW)))
                .map(SmsMessage::getAutomationKey)
                .orElse(null);
    }

    /** {@code sentAt} is null if this link target was never sent to this phone at all — distinct
     * from "sent but not yet clicked" ({@code sentAt} set, {@code clickedAt} null) — so a caller
     * (the contact sidebar) can tell "never asked" apart from "asked, didn't click yet" apart from
     * "clicked on {clickedAt}". Both are the *most recent* occurrence, not the first — see
     * {@link com.salonreview.repo.SmsMessageRepository#findLatestLinkSentAt}/{@code #findLatestLinkClickedAt}. */
    public record LinkEngagement(Instant sentAt, Instant clickedAt) {}

    public LinkEngagement linkEngagement(Long businessId, String phoneNumber, String linkTarget) {
        String normalized = PhoneNumbers.normalize(phoneNumber);
        return new LinkEngagement(
                repository.findLatestLinkSentAt(businessId, normalized, linkTarget),
                repository.findLatestLinkClickedAt(businessId, normalized, linkTarget)
        );
    }

    public long unreadCount(Long businessId) {
        return repository.countByBusinessIdAndDirectionAndReadAtIsNull(businessId, "INBOUND")
                + (emails == null ? 0 : emails.unreadCount(businessId));
    }

    /** Applies a Twilio delivery-status callback to the row it was sent from — see
     * {@code TwilioStatusCallbackController}. No-op if the SID doesn't match any row (already
     * deleted, or a SID from before this tracking existed). Not business-scoped: the SID is
     * Twilio's own globally unique identifier and the row it resolves to already carries its own
     * business_id, same reasoning as {@code SmsMessageRepository#findByTwilioMessageSid}. */
    @Transactional
    public void updateDeliveryStatus(String twilioMessageSid, String deliveryStatus, String errorCode) {
        if (twilioMessageSid == null) {
            return;
        }
        repository.findByTwilioMessageSid(twilioMessageSid).ifPresent(m -> {
            m.setDeliveryStatus(deliveryStatus);
            m.setDeliveryErrorCode(errorCode);
            m.setDeliveryErrorMessage(describeError(errorCode));
            m.setDeliveryUpdatedAt(Instant.now());
            repository.save(m);
            events.broadcast(m.getPhoneNumber());
            boolean bad = "failed".equals(deliveryStatus) || "undelivered".equals(deliveryStatus);
            if (bad && failureAlerts != null) {
                failureAlerts.alert(m, errorCode, describeError(errorCode), deliveryStatus);
            }
        });
    }

    /** Idempotent — marking an already-read message read again leaves its original {@code readAt}
     * untouched and doesn't error (see spec.md "Marking an already-read message read again is a
     * no-op"). {@code businessId} scopes the lookup so a message id from another business's table
     * 404s (silently no-ops here) instead of being mutable cross-tenant. */
    public void markRead(Long businessId, long messageId) {
        Optional<SmsMessage> found = repository.findById(messageId);
        if (found.isEmpty() || !found.get().getBusinessId().equals(businessId)) {
            return;
        }
        SmsMessage message = found.get();
        if (message.getReadAt() == null) {
            message.setReadAt(Instant.now());
            repository.save(message);
            events.broadcast(message.getPhoneNumber());
        }
    }

    /** Marks an entire phone number's thread read in one write — the manager conversation view
     * (see MessagesView) calls this on opening a thread, the same moment it optimistically zeroes
     * the badge locally, so the two actually agree afterward. Before this existed, that view only
     * updated its own local state; the backend's read_at never changed, so the next unread-count
     * poll (MessagesNotifierIcon, ~25s) would see the thread as still unread and the badge would
     * silently revert — the automation hub's SmsActivityLog page didn't have this problem because
     * it already called the single-message {@link #markRead} endpoint per row on click.
     *
     * Only broadcasts when it actually flipped a row — same conditional-broadcast convention as
     * {@link #markRead}. MessagesView also calls this every time a live SSE "update" for the
     * open thread arrives (so a message that comes in while the manager is already looking at it
     * gets marked read too), which — before this guard — always re-broadcast even when every
     * message was already read, producing a self-sustaining broadcast → refetch → re-mark-read →
     * broadcast loop for as long as a thread stayed open. That loop kept forcing the thread's
     * message list to re-render and snap back to the bottom (see MessagesView's
     * isNearBottomRef-driven scrollIntoView), which is what actually showed up as the view
     * "jittering" while a manager tried to scroll a long, already-read thread (found live
     * 2026-08-21). */
    @Transactional
    public void markThreadRead(Long businessId, String phoneNumber) {
        String normalized = PhoneNumbers.normalize(phoneNumber);
        Instant now = Instant.now();
        int updated = repository.markThreadRead(businessId, normalized, now, now.minus(MANUAL_UNREAD_GRACE));
        if (emails != null) {
            updated += emails.markThreadRead(businessId, normalized, now.minus(MANUAL_UNREAD_GRACE));
        }
        if (updated > 0) {
            events.broadcast(normalized);
        }
    }

    /** A rating reply such as "5" or "5, thanks!" that the review flow already answered with the Google review ask needs no
     * person: it is marked read so the conversation does not sit in the inbox as unread. Anything longer than
     * {@link #AUTO_READ_MAX_LENGTH} characters stays unread, and so does every negative rating (staff must act on those). */
    static final int AUTO_READ_MAX_LENGTH = 30;

    /** After "Mark as unread" a read request for the same thread is ignored for this long: a browser tab or a second
     * device that still has the thread open re-reads it within a second or two, and that must not cancel the flag. */
    static final java.time.Duration MANUAL_UNREAD_GRACE = java.time.Duration.ofSeconds(20);

    @Transactional
    public void markFlowReplyRead(Long flowId, String phoneNumber) {
        if (flowId == null) return;
        if (repository.markFlowRepliesRead(flowId, Instant.now(), AUTO_READ_MAX_LENGTH) > 0) {
            events.broadcast(PhoneNumbers.normalize(phoneNumber));
        }
    }

    /** "Mark as unread" — a manual reminder flag on a conversation, same convention as every
     * mainstream messaging client (Gmail, iMessage, WhatsApp): un-reads just the most recent
     * inbound message, not the whole read history, so the conversation shows as needing attention
     * again next time the inbox is opened. See SmsMessageRepository#markLastInboundUnread. */
    @Transactional
    public void markThreadUnread(Long businessId, String phoneNumber) {
        String normalized = PhoneNumbers.normalize(phoneNumber);
        // Only the newest incoming message becomes unread, whichever channel it came on.
        Optional<Instant> email = emails == null ? Optional.empty() : emails.latestInboundAt(businessId, normalized);
        boolean emailIsNewer = email.isPresent() && repository
                .findFirstByBusinessIdAndPhoneNumberAndDirectionOrderByCreatedAtDesc(businessId, normalized, "INBOUND")
                .map(sms -> sms.getCreatedAt() == null || sms.getCreatedAt().isBefore(email.get()))
                .orElse(true);
        if (emailIsNewer) {
            emails.markLastInboundUnread(businessId, normalized);
        } else {
            repository.markLastInboundUnread(businessId, normalized);
        }
        events.broadcast(normalized);
    }
}
