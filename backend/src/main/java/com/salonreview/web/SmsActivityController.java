package com.salonreview.web;

import com.salonreview.ai.LanguageResolver;
import com.salonreview.ai.SmsDraftService;
import com.salonreview.config.AppUserPrincipal;
import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.domain.BlockedNumber;
import com.salonreview.domain.SmsMessage;
import com.salonreview.marketing.MarketingContactsService;
import com.salonreview.repo.AppUserRepository;
import com.salonreview.repo.BlockedNumberRepository;
import com.salonreview.domain.WinbackEmailSend;
import com.salonreview.repo.SmsMessageRepository.ConversationSummaryProjection;
import com.salonreview.repo.WinbackEmailSendRepository;
import com.salonreview.sms.CheckoutReviewLinks;
import com.salonreview.sms.SmsEventBroadcaster;
import com.salonreview.sms.SmsMediaService;
import com.salonreview.sms.SmsMessageLogService;
import com.salonreview.sms.SmsReactionService;
import com.salonreview.sms.TwilioSmsService;
import com.salonreview.util.PhoneNumbers;
import com.salonreview.web.dto.MarketingContactDto;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Full SMS activity log (sent + received, regardless of automation) backing the
 * {@code /owner/automations} hub's inbox view, plus the manager-facing per-customer conversation
 * view at {@code /admin/messages} — see openspec/changes/sms-automations-hub design.md D9 and
 * openspec/changes/lead-followup-and-manager-inbox design.md D6-D9. MANAGER access to everything
 * under {@code /activity/**} (this whole controller) is granted in
 * {@link com.salonreview.config.SecurityConfig}; the automation enable/disable toggle in
 * {@code SmsAutomationController} stays OWNER-only.
 */
@RestController
@RequestMapping("/api/owner/automations/activity")
public class SmsActivityController {

    private final SmsMessageLogService service;
    private final TwilioSmsService smsService;
    private final MarketingContactsService contactsService;
    private final BlockedNumberRepository blockedNumberRepository;
    private final SmsEventBroadcaster events;
    private final SmsMediaService mediaService;
    private final SmsReactionService reactionService;
    private final SmsDraftService draftService;
    private final AppUserRepository users;
    private final CurrentBusinessContext currentBusinessContext;
    private final WinbackEmailSendRepository winbackEmailSendRepository;

    private com.salonreview.intake.IntakeSmsStatus intakeStatus;

    /** Setter so existing tests that build this controller directly stay unchanged. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIntakeStatus(com.salonreview.intake.IntakeSmsStatus intakeStatus) {
        this.intakeStatus = intakeStatus;
    }

    private com.salonreview.email.EmailStore emailStore;
    private com.salonreview.email.EmailDirectory emailDirectory;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEmail(com.salonreview.email.EmailStore store, com.salonreview.email.EmailDirectory directory) {
        this.emailStore = store;
        this.emailDirectory = directory;
    }

    private Map<Long, com.salonreview.intake.IntakeSmsStatus.Chip> intakeChips(List<SmsMessage> messages) {
        return intakeStatus == null ? Map.of() : intakeStatus.forMessages(currentBusinessContext.id(), messages);
    }

    public SmsActivityController(SmsMessageLogService service, TwilioSmsService smsService,
                                  MarketingContactsService contactsService,
                                  BlockedNumberRepository blockedNumberRepository,
                                  SmsEventBroadcaster events, SmsMediaService mediaService,
                                  SmsReactionService reactionService, SmsDraftService draftService,
                                  AppUserRepository users, CurrentBusinessContext currentBusinessContext,
                                  WinbackEmailSendRepository winbackEmailSendRepository) {
        this.service = service;
        this.smsService = smsService;
        this.contactsService = contactsService;
        this.blockedNumberRepository = blockedNumberRepository;
        this.events = events;
        this.mediaService = mediaService;
        this.reactionService = reactionService;
        this.draftService = draftService;
        this.users = users;
        this.currentBusinessContext = currentBusinessContext;
        this.winbackEmailSendRepository = winbackEmailSendRepository;
    }

    public record SmsMediaDto(String url, String contentType) {}

    /** The customer's emoji reaction on this message — an Apple tapback-over-SMS text (e.g.
     * {@code Loved "..."}), matched back to it — see {@code SmsReactionService}. */
    public record SmsReactionDto(String emoji) {}

    /** The evening email follow-up tied to this specific outbound SMS, if this send was a
     * candidate for one (see {@code WinbackEmailFallbackScheduler}) — {@code null} on every other
     * message. {@code state} is {@code SENT} or one of the {@code SKIPPED_*}/{@code SEND_FAILED}
     * reasons (see {@link WinbackEmailSend}); {@code contentHtml} is only ever set for {@code SENT}.
     * Lets the manager conversation view show the whole story under the original SMS bubble:
     * sent → (no click/reply) → followed up by email → opened/clicked or not. */
    public record EmailFollowUpDto(String state, String emailAddress, Instant sentAt, Instant openedAt,
                                    Instant clickedAt, String contentHtml) {}

    /** One row of the flat "Emails" tab log (see {@link #emailSends()}) — same shape as {@link
     * EmailFollowUpDto} plus {@code id} (React list key) and {@code automationKey} (which campaign
     * this was), since this view isn't anchored under a specific SMS bubble the way that one is. */
    public record EmailSendDto(Long id, String automationKey, String emailAddress, String state, Instant sentAt,
                                Instant openedAt, Instant clickedAt, String contentHtml) {}

    public record SmsMessageDto(long id, String direction, String automationKey, String phoneNumber,
                                 String templateKey, String body, String status, String reason,
                                 String linkTarget, Instant clickedAt, Instant readAt, Instant createdAt,
                                 String deliveryStatus, String deliveryErrorMessage, Instant deliveryUpdatedAt,
                                 List<SmsMediaDto> media, List<SmsReactionDto> reactions,
                                 EmailFollowUpDto emailFollowUp,
                                 com.salonreview.intake.IntakeSmsStatus.Chip intake) {}

    public record ConversationDto(String phoneNumber, Instant lastMessageAt, String lastMessageBody,
                                   String lastMessageDirection, long unreadCount,
                                   String givenName, String familyName, boolean smsConsent,
                                   String squareProfileUrl, String lastMessageDeliveryStatus,
                                   String lastMessageDeliveryErrorMessage, boolean hasNegativeFeedback,
                                   boolean vip, Integer visitCount, boolean blocked, boolean optedOut,
                                   boolean clickedGoogleReview, boolean clickedYelpReview,
                                   boolean clickedFeedbackForm, boolean flaggedAsSpam,
                                   List<String> nameAlternates, String lastMessageChannel) {}

    public record ReplyRequest(String phoneNumber, String body) {}

    public record ReplyResult(boolean sent, String reason, String detail) {
        public ReplyResult(boolean sent, String reason) {
            this(sent, reason, null);
        }
    }

    public record ConversationSearchHitDto(String phoneNumber, String snippet, String direction, Instant matchedAt) {}

    public record DraftReplyResult(String body, String model) {}

    /** One page of {@link #conversations}, cursor-paginated for the manager conversation view's
     * "load more on scroll" — see {@link SmsMessageLogService#conversationsPage}.
     * {@code nextCursor} is the ISO-8601 {@code lastMessageAt} of the last item in {@code items},
     * to be passed back as the next request's {@code cursor}; {@code null} when {@code items} is
     * empty. {@code hasMore} is only a hint (there may be another page even further back with zero
     * conversations older than any remaining cursor) but is exact in the common case: {@code true}
     * only when a full page came back, so the client stops paging the instant a short page proves
     * there's nothing left. */
    public record ConversationPageDto(List<ConversationDto> items, String nextCursor, boolean hasMore) {}

    private static final int DEFAULT_CONVERSATIONS_PAGE_SIZE = 10;
    private static final int MAX_CONVERSATIONS_PAGE_SIZE = 50;
    private static final int MAX_UNREAD_CONVERSATIONS = 200;

    @GetMapping
    public List<SmsMessageDto> search(@RequestParam(required = false) String phoneNumber,
                                       @RequestParam(required = false) String direction,
                                       @RequestParam(required = false) String automationKey,
                                       @RequestParam(defaultValue = "100") int limit) {
        int bounded = Math.min(Math.max(limit, 1), 500);
        List<SmsMessage> messages = service.search(currentBusinessContext.id(), phoneNumber, direction, automationKey,
                        PageRequest.of(0, bounded, Sort.by(Sort.Direction.DESC, "createdAt")))
                .getContent();
        List<Long> ids = messages.stream().map(SmsMessage::getId).toList();
        Map<Long, List<SmsMediaService.MediaInfo>> media = mediaService.mediaForMessages(ids);
        Map<Long, List<SmsReactionService.ReactionDto>> reactions = reactionService.reactionsForMessages(ids);
        var chips = intakeChips(messages);
        return messages.stream().map(m -> toDto(m, media, reactions, Map.of(), chips)).toList();
    }

    /** Outbound messages that did not reach the client (Twilio rejected, or later undelivered). */
    @GetMapping("/failed")
    public List<SmsMessageLogService.FailedMessage> failed(@RequestParam(defaultValue = "14") int days) {
        return service.failedOutbound(currentBusinessContext.id(), Math.max(1, Math.min(days, 90)));
    }

    @GetMapping("/unread-count")
    public Map<String, Long> unreadCount() {
        return Map.of("unreadCount", service.unreadCount(currentBusinessContext.id()));
    }

    /** Live-update feed for the manager conversation view (design "make Messages update itself
     * instead of needing a page refresh") — see SmsEventBroadcaster's own doc for why this carries
     * only a phone number, not the full changed state. SSE over polling: customer texts arrive
     * sporadically, so pushing the instant something changes beats either laggy (long interval) or
     * wasteful (short interval) polling, and this app already has one SSE precedent (RagController's
     * token streaming) to follow the same unbuffered-proxy pattern from. */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        return events.subscribe();
    }

    @PostMapping("/{id}/read")
    public void markRead(@PathVariable long id) {
        service.markRead(currentBusinessContext.id(), id);
    }

    /** Conversations with unread messages, most recent first: what the header's
     * MessagesNotifierIcon polls every 25s to sum the badge and raise notifications. It used to
     * return every conversation ever, which on a cold name cache meant hundreds of Square lookups,
     * 30-80s requests and gateway timeouts for the whole app. The full list is
     * {@link #conversationsPaged}. */
    @GetMapping("/conversations")
    public List<ConversationDto> conversations() {
        return enrich(service.conversationsPage(currentBusinessContext.id(), null, MAX_UNREAD_CONVERSATIONS, true));
    }

    /** Every email this business has ever sent through {@link WinbackEmailSend} — both the SMS
     * fallback automations (which also show inline under their own SMS bubble via {@code
     * emailFollowUp} above) and any pure-email campaign with no SMS leg at all (e.g. {@code
     * color_booster_winback_oneoff}, see {@code ColorBoosterWinbackOneOffService}), which has no
     * conversation thread to attach to. Backs the manager conversation view's separate "Emails"
     * tab — see {@code EmailSendsView.tsx}. Unbounded by design (unlike the paged conversation
     * list): this is a flat historical log, not a live inbox a manager scrolls through daily. */
    @GetMapping("/email-sends")
    public List<EmailSendDto> emailSends() {
        return winbackEmailSendRepository.findByBusinessIdOrderByCreatedAtDesc(currentBusinessContext.id()).stream()
                .map(w -> new EmailSendDto(w.getId(), w.getAutomationKey(), w.getEmailAddress(), w.getState(),
                        w.getCreatedAt(), w.getOpenedAt(), w.getEmailClickedAt(), w.getContentHtml()))
                .toList();
    }

    /** Cursor-paginated form of {@link #conversations()} — the manager conversation view's initial
     * page load and "load more" on scroll, kept small (default 10) so opening the page doesn't pay
     * for every conversation the salon has ever had. The {@link #conversations()} above
     * returns only unread conversations, for {@code MessagesNotifierIcon}. */
    @GetMapping("/conversations/paged")
    public ConversationPageDto conversationsPaged(@RequestParam(required = false) Instant cursor,
                                                    @RequestParam(defaultValue = "" + DEFAULT_CONVERSATIONS_PAGE_SIZE) int limit,
                                                    @RequestParam(defaultValue = "false") boolean unreadOnly) {
        int bounded = Math.min(Math.max(limit, 1), MAX_CONVERSATIONS_PAGE_SIZE);
        List<ConversationSummaryProjection> summaries = service.conversationsPage(currentBusinessContext.id(), cursor, bounded, unreadOnly);
        List<ConversationDto> items = enrich(summaries);
        String nextCursor = items.isEmpty() ? null : items.get(items.size() - 1).lastMessageAt().toString();
        boolean hasMore = items.size() == bounded;
        return new ConversationPageDto(items, nextCursor, hasMore);
    }

    /** Single-conversation refresh for one phone number — used by the manager conversation view to
     * update just the conversation a live SSE event or a just-sent reply touched, instead of
     * re-fetching (and truncating) its already-scrolled-open paginated list. 404 when this phone
     * number has no messages at all. */
    @GetMapping("/conversations/{phoneNumber}/summary")
    public ResponseEntity<ConversationDto> conversationSummary(@PathVariable String phoneNumber) {
        return service.conversationSummary(currentBusinessContext.id(), phoneNumber)
                .map(p -> enrich(List.of(p)).get(0))
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** Shared enrichment for every conversation-summary endpoint above: batch-resolves display
     * names, block status, spam flags, and clicked-link flags in one query each for the whole
     * batch (never one query per row — see the field-level batch-lookup doc comments below). */
    private List<ConversationDto> enrich(List<ConversationSummaryProjection> summaries) {
        List<String> phoneNumbers = summaries.stream().map(ConversationSummaryProjection::getPhoneNumber).toList();
        // Email-only conversations are keyed "email:..." and must stay out of the Square/phone name lookup.
        List<String> emailKeys = phoneNumbers.stream().filter(PhoneNumbers::isEmailKey).toList();
        Map<String, MarketingContactsService.ContactNameInfo> names = new java.util.HashMap<>(contactsService
                .resolveDisplayNames(phoneNumbers.stream().filter(k -> !PhoneNumbers.isEmailKey(k)).toList()));
        Set<String> suppressedKeys = new java.util.HashSet<>();
        if (!emailKeys.isEmpty() && emailDirectory != null) {
            long businessId = currentBusinessContext.id();
            emailDirectory.names(businessId, emailKeys).forEach((key, name) -> names.put(key,
                    new MarketingContactsService.ContactNameInfo(name, null, false, null, false, null)));
            emailStore.suppressedAmong(businessId, emailKeys.stream()
                            .map(k -> k.substring(PhoneNumbers.EMAIL_PREFIX.length())).toList())
                    .forEach(a -> suppressedKeys.add(PhoneNumbers.EMAIL_PREFIX + a));
        }
        // One batch lookup for the whole page, not one query per row — see
        // BlockedNumberRepository#findByPhoneNumberIn's own doc comment. Keyed to source (not just
        // a Set<String>) so the list can distinguish a manager's manual block from an automatic
        // one triggered by the customer replying STOP — see BlockedNumber#SOURCE_STOP_REQUEST.
        Map<String, String> blockedSources = new java.util.HashMap<>();
        for (BlockedNumber b : blockedNumberRepository.findByPhoneNumberIn(phoneNumbers)) {
            blockedSources.put(b.getPhoneNumber(), b.getSource());
        }
        // Same batching reasoning as blockedPhones above — see
        // SmsMessageLogService#phoneNumbersWithClickedLinkTarget's own doc comment. Quick-glance
        // "has this contact ever clicked the Google review / Yelp review / feedback form link"
        // icons for the conversation list — the fuller sent-vs-clicked-vs-never-sent detail with
        // dates already lives in the contact info panel (see MarketingContactDto.Contact); these
        // three flags are just the at-a-glance version so a manager doesn't have to open that
        // panel to see it.
        Set<String> clickedGoogleReview = service.phoneNumbersWithClickedLinkTarget(currentBusinessContext.id(), phoneNumbers, CheckoutReviewLinks.GOOGLE_REVIEW_TARGET);
        Set<String> clickedYelpReview = service.phoneNumbersWithClickedLinkTarget(currentBusinessContext.id(), phoneNumbers, CheckoutReviewLinks.YELP_REVIEW_TARGET);
        Set<String> clickedFeedbackForm = service.phoneNumbersWithClickedLinkTarget(currentBusinessContext.id(), phoneNumbers, CheckoutReviewLinks.FEEDBACK_FORM_TARGET);
        // Same batching reasoning as above — "has any outbound message to this number ever come
        // back flagged as spam or opted-out" (Twilio error 30007/21610), see
        // SmsMessageLogService#phoneNumbersFlaggedAsSpam. The full reason/date is already visible
        // on the individual message bubble; this is just the at-a-glance list-row version.
        Set<String> flaggedAsSpam = service.phoneNumbersFlaggedAsSpam(currentBusinessContext.id(), phoneNumbers);
        return summaries.stream()
                .map(p -> toConversationDto(p, names.get(p.getPhoneNumber()),
                        blockedSources.containsKey(p.getPhoneNumber()) || suppressedKeys.contains(p.getPhoneNumber()),
                        BlockedNumber.SOURCE_STOP_REQUEST.equals(blockedSources.get(p.getPhoneNumber())),
                        clickedGoogleReview.contains(p.getPhoneNumber()), clickedYelpReview.contains(p.getPhoneNumber()),
                        clickedFeedbackForm.contains(p.getPhoneNumber()),
                        flaggedAsSpam.contains(p.getPhoneNumber())))
                .toList();
    }

    /** Full chronological thread for one phone number — the manager conversation view's selected-
     * thread panel. */
    @GetMapping("/conversations/{phoneNumber}")
    public List<SmsMessageDto> thread(@PathVariable String phoneNumber) {
        List<SmsMessage> messages = service.thread(currentBusinessContext.id(), phoneNumber);
        List<Long> ids = messages.stream().map(SmsMessage::getId).toList();
        Map<Long, List<SmsMediaService.MediaInfo>> media = mediaService.mediaForMessages(ids);
        Map<Long, List<SmsReactionService.ReactionDto>> reactions = reactionService.reactionsForMessages(ids);
        Map<Long, WinbackEmailSend> emailFollowUps = winbackEmailSendRepository.findBySmsMessageIdIn(ids).stream()
                .collect(java.util.stream.Collectors.toMap(WinbackEmailSend::getSmsMessageId, w -> w));
        var chips = intakeChips(messages);
        return messages.stream().map(m -> toDto(m, media, reactions, emailFollowUps, chips)).toList();
    }

    /** Marks every unread inbound message in this phone number's thread read — called when the
     * manager conversation view opens a thread, so the unread badge (polled by
     * MessagesNotifierIcon) actually reflects it afterward rather than reverting on the next poll.
     * See SmsMessageLogService#markThreadRead's own doc for why the single-message {@link #markRead}
     * endpoint alone wasn't enough here. */
    public record RenameRequest(String name) {}

    public record RenameResult(String givenName, String familyName, List<String> nameAlternates) {}

    @PutMapping("/conversations/{phoneNumber}/name")
    public RenameResult rename(@PathVariable String phoneNumber, @RequestBody RenameRequest req) {
        try {
            MarketingContactsService.ContactNameInfo info = contactsService.renameCustomer(phoneNumber, req.name());
            return new RenameResult(info.givenName(), info.familyName(), info.alternateNames());
        } catch (MarketingContactsService.NameChangeException e) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @PostMapping("/conversations/{phoneNumber}/read")
    public void markThreadRead(@PathVariable String phoneNumber) {
        service.markThreadRead(currentBusinessContext.id(), phoneNumber);
    }

    /** "Mark as unread" — a manual reminder flag on the conversation, matching every mainstream
     * messaging client's convention (Gmail, iMessage, WhatsApp). See
     * SmsMessageLogService#markThreadUnread. */
    @PostMapping("/conversations/{phoneNumber}/unread")
    public void markThreadUnread(@PathVariable String phoneNumber) {
        service.markThreadUnread(currentBusinessContext.id(), phoneNumber);
    }

    /** "Block number" — see TwilioSmsService, the single choke point every outbound SMS
     * (automated or manual) already goes through, which refuses to send to any number in this
     * table. Idempotent: blocking an already-blocked number just re-saves the same row. */
    @PostMapping("/conversations/{phoneNumber}/block")
    public void blockNumber(@PathVariable String phoneNumber) {
        String normalized = PhoneNumbers.normalize(phoneNumber);
        if (PhoneNumbers.isEmailKey(normalized)) {
            emailStore.suppress(currentBusinessContext.id(), normalized.substring(PhoneNumbers.EMAIL_PREFIX.length()),
                    "blocked by staff");
            events.broadcast(normalized);
            return;
        }
        blockedNumberRepository.save(BlockedNumber.builder().phoneNumber(normalized).build());
        events.broadcast(normalized);
    }

    @DeleteMapping("/conversations/{phoneNumber}/block")
    public void unblockNumber(@PathVariable String phoneNumber) {
        String normalized = PhoneNumbers.normalize(phoneNumber);
        if (PhoneNumbers.isEmailKey(normalized)) {
            emailStore.unsuppress(currentBusinessContext.id(), normalized.substring(PhoneNumbers.EMAIL_PREFIX.length()));
            events.broadcast(normalized);
            return;
        }
        blockedNumberRepository.deleteById(normalized);
        events.broadcast(normalized);
    }

    /** This phone number's marketing profile (name, email, submission/appointment history), for
     * the conversation view's contact info sidebar — serializes as a JSON {@code null} body (via
     * Jackson's jdk8 module, on by default in Spring Boot) if this number never went through the
     * tracked capture flow (e.g. a checkout-review text sent purely from Square payment data,
     * with no matching marketing.contacts row) — never an empty/no body, which a bare
     * {@code null} return value would produce and which breaks a caller doing {@code res.json()}. */
    @GetMapping("/conversations/{phoneNumber}/contact")
    public Optional<MarketingContactDto.Contact> contact(@PathVariable String phoneNumber) {
        return PhoneNumbers.isEmailKey(phoneNumber) ? Optional.empty() : contactsService.contactByPhone(phoneNumber);
    }

    /** AI-drafted reply suggestion ("Generate" button in the manager conversation view) — see
     * {@link SmsDraftService}. Returns a draft only; the manager reviews/edits it in the composer
     * before actually sending via {@link #reply}. 404 when the feature is disabled (ships-dark
     * convention, same as every other AI feature), 502 if the Claude call itself fails. */
    @PostMapping("/conversations/{phoneNumber}/draft-reply")
    public ResponseEntity<DraftReplyResult> draftReply(@PathVariable String phoneNumber,
                                                         @AuthenticationPrincipal AppUserPrincipal me) {
        return draftService.draft(phoneNumber, LanguageResolver.resolve(users, me), currentBusinessContext.id())
                .map(d -> ResponseEntity.ok(new DraftReplyResult(d.body(), d.model())))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** Message-content search across every conversation — backs the manager conversation view's
     * search box for matches buried in a thread's older history (name/phone filtering happens
     * client-side against the already-loaded conversation list; see
     * SmsMessageLogService#searchConversations). */
    @GetMapping("/search")
    public List<ConversationSearchHitDto> search(@RequestParam String q) {
        return service.searchConversations(currentBusinessContext.id(), q).stream()
                .map(h -> new ConversationSearchHitDto(h.phoneNumber(), h.snippet(), h.direction(), h.matchedAt()))
                .toList();
    }

    /** A manager/owner's freeform reply — bypasses templates and automation/consent gating
     * entirely (design.md D9). */
    @PostMapping("/reply")
    public ReplyResult reply(@RequestBody ReplyRequest request, @AuthenticationPrincipal AppUserPrincipal me) {
        var result = smsService.sendManual(currentBusinessContext.id(), request.phoneNumber(), request.body(), me == null ? null : me.getUserId());
        return new ReplyResult(result.sent(), result.reason(), result.detail());
    }

    /** Same as {@link #reply}, with one or more photo attachments — multipart, not JSON, since a
     * plain {@code forwardToBackend}/JSON body can't carry file bytes (see the frontend's
     * hand-written proxy route mirroring {@code /api/owner/staff-documents}). {@code body} is
     * optional — a pure-photo MMS with no text is valid. */
    @PostMapping(value = "/reply-with-media", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ReplyResult replyWithMedia(@RequestParam String phoneNumber,
                                       @RequestParam(required = false) String body,
                                       @RequestParam("files") List<MultipartFile> files,
                                       @AuthenticationPrincipal AppUserPrincipal me) throws IOException {
        var result = smsService.sendManualWithMedia(currentBusinessContext.id(), phoneNumber, body, files, me == null ? null : me.getUserId());
        return new ReplyResult(result.sent(), result.reason(), result.detail());
    }

    private static SmsMessageDto toDto(SmsMessage m, Map<Long, List<SmsMediaService.MediaInfo>> mediaByMessage,
                                        Map<Long, List<SmsReactionService.ReactionDto>> reactionsByMessage,
                                        Map<Long, WinbackEmailSend> emailFollowUpsByMessage,
                                        Map<Long, com.salonreview.intake.IntakeSmsStatus.Chip> intakeByMessage) {
        List<SmsMediaDto> media = mediaByMessage.getOrDefault(m.getId(), Collections.emptyList()).stream()
                .map(mi -> new SmsMediaDto(mi.url(), mi.contentType()))
                .toList();
        List<SmsReactionDto> reactions = reactionsByMessage.getOrDefault(m.getId(), Collections.emptyList()).stream()
                .map(r -> new SmsReactionDto(r.emoji()))
                .toList();
        WinbackEmailSend w = emailFollowUpsByMessage.get(m.getId());
        EmailFollowUpDto emailFollowUp = w == null ? null
                : new EmailFollowUpDto(w.getState(), w.getEmailAddress(), w.getCreatedAt(), w.getOpenedAt(),
                        w.getEmailClickedAt(), w.getContentHtml());
        return new SmsMessageDto(m.getId(), m.getDirection(), m.getAutomationKey(), m.getPhoneNumber(),
                m.getTemplateKey(), m.getBody(), m.getStatus(), m.getReason(),
                m.getLinkTarget(), m.getClickedAt(), m.getReadAt(), m.getCreatedAt(),
                m.getDeliveryStatus(), m.getDeliveryErrorMessage(), m.getDeliveryUpdatedAt(), media, reactions,
                emailFollowUp, intakeByMessage.get(m.getId()));
    }

    private static ConversationDto toConversationDto(ConversationSummaryProjection p,
                                                       MarketingContactsService.ContactNameInfo nameInfo,
                                                       boolean blocked, boolean optedOut, boolean clickedGoogleReview,
                                                       boolean clickedYelpReview, boolean clickedFeedbackForm,
                                                       boolean flaggedAsSpam) {
        return new ConversationDto(p.getPhoneNumber(), p.getLastMessageAt(), p.getLastMessageBody(),
                p.getLastMessageDirection(), p.getUnreadCount(),
                nameInfo == null ? null : nameInfo.givenName(),
                nameInfo == null ? null : nameInfo.familyName(),
                nameInfo != null && nameInfo.smsConsent(),
                nameInfo == null ? null : nameInfo.squareProfileUrl(),
                p.getLastMessageDeliveryStatus(), p.getLastMessageDeliveryErrorMessage(), p.getHasNegativeFeedback(),
                nameInfo != null && nameInfo.vip(),
                nameInfo == null ? null : nameInfo.visitCount(),
                blocked, optedOut, clickedGoogleReview, clickedYelpReview, clickedFeedbackForm, flaggedAsSpam,
                nameInfo == null || nameInfo.alternateNames() == null ? List.of() : nameInfo.alternateNames(),
                p.getLastMessageChannel() == null ? "SMS" : p.getLastMessageChannel());
    }
}
