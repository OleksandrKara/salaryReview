package com.salonreview.sms;

import com.salonreview.domain.MessageAttachment;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.config.TwilioInboundProperties;
import com.salonreview.domain.BlockedNumber;
import com.salonreview.domain.SmsMessage;
import com.salonreview.domain.SmsReplyFlow;
import com.salonreview.domain.TwilioSmsConfig;
import com.salonreview.marketing.MarketingContactsService;
import com.salonreview.marketing.LeadIntakeService;
import com.salonreview.marketing.SmsWebsiteLeadService;
import com.salonreview.repo.BlockedNumberRepository;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.repo.SmsReplyFlowRepository;
import com.salonreview.repo.TwilioSmsConfigRepository;
import com.salonreview.telegram.TelegramNotificationService;
import com.salonreview.util.PhoneNumbers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Receives Twilio's inbound-SMS webhook and branches the checkout-review-request automation's
 * reply — see openspec/changes/sms-automations-hub design.md D4. {@code permitAll()} in
 * {@link com.salonreview.config.SecurityConfig}; auth is the HMAC signature check below, not a
 * session (Twilio has none).
 */
@RestController
public class TwilioInboundSmsController {

    private static final Logger log = LoggerFactory.getLogger(TwilioInboundSmsController.class);

    /** The standard CTIA/Twilio opt-out keyword set (see Twilio's Advanced Opt-Out docs) — an
     * exact, whole-body match (case-insensitive, trimmed) only, never a substring match, so a
     * message that merely mentions "stop" mid-sentence ("please stop calling me at night") is
     * never mistaken for a legal opt-out request. This account's Twilio number does not have
     * Advanced Opt-Out intercepting these before they reach this webhook, so without this check
     * they were logged as ordinary free-text replies with no marking and no effect on future
     * sends — exactly the gap that was reported. */
    private static final Set<String> OPT_OUT_KEYWORDS =
            Set.of("STOP", "STOPALL", "UNSUBSCRIBE", "CANCEL", "END", "QUIT");

    private final TwilioInboundProperties properties;
    private final SmsMessageLogService messageLogService;
    private final SmsReplyFlowRepository replyFlowRepository;
    private final CheckoutReviewReplyService replyService;
    private final TelegramNotificationService telegramService;
    private final MarketingContactsService contactsService;
    private final BlockedNumberRepository blockedNumberRepository;
    private final SmsMediaService mediaService;
    private final SmsReactionService reactionService;
    private final BusinessRepository businesses;
    private final TwilioSmsConfigRepository twilioConfigs;
    private final CurrentBusinessContext currentBusinessContext;
    private final SmsWebsiteLeadService websiteLeadService;
    private final LeadIntakeService leadIntake;
    private final FirstContactAutoReplyService autoReplyService;
    private final ClosedTodayAutoReplyService closedTodayAutoReplyService;

    /** Carrier-supplied sender location, kept on the lead touch. */
    private static String smsPayload(Map<String, String> params, boolean tapMatched) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (tapMatched) out.put(com.salonreview.marketing.LeadFollowUpService.TAP_MATCHED_KEY, "1");
        for (String k : new String[]{"FromCity", "FromState", "FromZip", "FromCountry", "To"}) {
            String v = params.get(k);
            if (v != null && !v.isBlank()) out.put(k, v);
        }
        if (out.isEmpty()) return null;
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(out);
        } catch (Exception e) {
            return null;
        }
    }

    public TwilioInboundSmsController(TwilioInboundProperties properties, SmsMessageLogService messageLogService,
                                       SmsReplyFlowRepository replyFlowRepository, CheckoutReviewReplyService replyService,
                                       TelegramNotificationService telegramService, MarketingContactsService contactsService,
                                       BlockedNumberRepository blockedNumberRepository, SmsMediaService mediaService,
                                       SmsReactionService reactionService, BusinessRepository businesses,
                                       TwilioSmsConfigRepository twilioConfigs, CurrentBusinessContext currentBusinessContext,
                                       SmsWebsiteLeadService websiteLeadService,
                                       LeadIntakeService leadIntake,
                                       FirstContactAutoReplyService autoReplyService,
                                       ClosedTodayAutoReplyService closedTodayAutoReplyService) {
        this.properties = properties;
        this.messageLogService = messageLogService;
        this.replyFlowRepository = replyFlowRepository;
        this.replyService = replyService;
        this.telegramService = telegramService;
        this.contactsService = contactsService;
        this.blockedNumberRepository = blockedNumberRepository;
        this.mediaService = mediaService;
        this.reactionService = reactionService;
        this.businesses = businesses;
        this.twilioConfigs = twilioConfigs;
        this.currentBusinessContext = currentBusinessContext;
        this.websiteLeadService = websiteLeadService;
        this.leadIntake = leadIntake;
        this.autoReplyService = autoReplyService;
        this.closedTodayAutoReplyService = closedTodayAutoReplyService;
    }

    @PostMapping(value = "/api/public/sms/inbound", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> receive(@RequestHeader(value = "X-Twilio-Signature", required = false) String signature,
                                         @RequestParam Map<String, String> params) {
        if (!properties.isConfigured() || !TwilioSignature.valid(properties.getAuthToken(), properties.getWebhookUrl(), params, signature)) {
            log.warn("Twilio inbound SMS rejected — missing/invalid signature");
            return ResponseEntity.status(401).build();
        }

        // Webhooks are unauthenticated (no session), but Twilio's own "To" field (the salon's
        // number the customer texted) is real business signal now that twilio_sms_config is
        // business-scoped (V95/V103) — resolve the real business from it instead of hardcoding.
        // Falls back to legacySmsBusiness() only for an unrecognized destination number, which
        // shouldn't happen in practice but must not 500/drop the message if it ever does.
        String to = params.get("To");
        Long businessId = (to == null ? Optional.<TwilioSmsConfig>empty() : twilioConfigs.findByFromPhoneNumber(to))
                .map(TwilioSmsConfig::getBusinessId)
                .orElseGet(() -> {
                    log.warn("Twilio inbound SMS to unrecognized number \"{}\" — falling back to legacySmsBusiness()", to);
                    return businesses.legacySmsBusiness().getId();
                });
        String from = params.get("From");
        String body = params.getOrDefault("Body", "");
        if (from == null || from.isBlank()) {
            return ResponseEntity.ok().build();
        }

        boolean isOptOut = OPT_OUT_KEYWORDS.contains(body.trim().toUpperCase(Locale.US));

        // Log unconditionally — even a reply that matches no pending flow (or is itself an
        // opt-out) needs to be visible in the hub's inbox (see design.md D9).
        Optional<SmsReplyFlow> pending = replyFlowRepository
                .findFirstByBusinessIdAndPhoneNumberAndStateOrderByCreatedAtDesc(businessId, from, SmsReplyFlow.STATE_AWAITING_REPLY);
        // Only checkout_review_request opens a durable SmsReplyFlow; every other automation
        // (lead_follow_up, same_day_rebooking_discount, lapsed_customer_winback,
        // repeat_customer_winback, ...) falls back to "whatever we most recently texted this
        // number" so a genuine reply still shows up as a tracked reply for that automation instead
        // of being silently unattributed — see SmsMessageLogService#mostRecentAutomationKey.
        String automationKey = pending.map(SmsReplyFlow::getAutomationKey)
                .orElseGet(() -> messageLogService.mostRecentAutomationKey(businessId, from));
        SmsMessage logged = messageLogService.logInbound(businessId, from, body, automationKey);
        logged.setTwilioMessageSid(params.get("MessageSid"));
        // Links this reply back to the flow it answered and records its parsed 1-5 rating (V120,
        // backs /owner/reviews) — independent of the positive/negative branch decision below,
        // which stays exactly as it already was (see CheckoutReviewRatingParser's own doc).
        pending.ifPresent(flow -> {
            logged.setReplyFlowId(flow.getId());
            CheckoutReviewRatingParser.parse(body).ifPresent(logged::setRating);
        });
        messageLogService.save(logged);

        // A STOP-style reply is a legally binding opt-out (TCPA/CTIA) — block the number right
        // away so every later step in this handler (and every future automation/manual send, via
        // TwilioSmsService's single choke point) already sees it as blocked. Insert-if-absent
        // rather than always re-saving (unlike the manual "Block number" action's own doc comment)
        // so a customer who already blocked themselves, then texts STOP again, doesn't churn
        // blocked_at or downgrade an existing manual block's source.
        String normalizedFrom = PhoneNumbers.normalize(from);
        if (isOptOut && !blockedNumberRepository.existsById(normalizedFrom)) {
            blockedNumberRepository.save(BlockedNumber.builder()
                    .phoneNumber(normalizedFrom).source(BlockedNumber.SOURCE_STOP_REQUEST).build());
            log.info("Number blocked — replied with opt-out keyword");
        }

        // MMS photos, if any — see SmsMediaService's own doc for why this is best-effort and
        // never blocks the rest of this handler (the text/thread above is already durable).
        List<MessageAttachment> media = mediaService.ingestInboundMedia(businessId, logged.getId(), params);
        int attachmentCount = SmsMediaService.attachmentCount(params);

        // An Apple tapback-over-SMS reaction (e.g. `Loved "..."`) still lands here as an ordinary
        // text — it's logged above like any other inbound message either way — but if it parses and
        // matches one of the salon's recent sends, it's also attached as a reaction on that message
        // (see design context: owner wants to see when a customer reacts to a specific message).
        // Best-effort, same reasoning as the media ingestion above.
        reactionService.tryAttachCustomerReaction(businessId, from, body);

        // A text sent from the website's Text button carries a short ref code tying it to that
        // visit: creates the lead's contact with the visit's traffic source and tells staff where
        // it came from (see SmsWebsiteLeadService). Never throws; empty for any other text.
        Optional<SmsWebsiteLeadService.Capture> websiteCapture = websiteLeadService.captureDetailed(businessId, from, body);
        String websiteContext = websiteCapture.map(SmsWebsiteLeadService.Capture::context).orElse(null);
        String tapAttribution = websiteCapture.map(SmsWebsiteLeadService.Capture::attribution).orElse(null);
        // The lead carries this visit's own source; the contact keeps its first touch.
        String tapTrafficSource = websiteCapture.map(SmsWebsiteLeadService.Capture::trafficSource).orElse(null);

        // Every inbound text is a lead: tie it to a Square profile with its source (never duplicates; see LeadIntakeService).
        if (!isOptOut) {
            try {
                leadIntake.capture(new LeadIntakeService.Lead(businessId, websiteContext != null ? "SMS" : "Text", tapTrafficSource, from, null, null, null, "sms:" + params.get("MessageSid"), smsPayload(params, tapTrafficSource != null), tapAttribution));
            } catch (RuntimeException e) {
                log.warn("Inbound SMS lead intake failed, continuing with the alert: {}", e.toString());
            }
        }

        // A customer reply always needs a human's attention right away, not just a dashboard entry
        // nobody's actively watching — see openspec/changes/sms-automations-hub proposal.md. Name
        // resolution is best-effort (same ladder resolveDisplayNames already uses for the Messages
        // page itself) — a phone number with nothing resolvable still gets an alert, just without
        // a name in the header. Skipped entirely for a number a manager has blocked (see V61) —
        // the message itself is still logged above (so it's visible if anyone opens that thread),
        // just without pinging Telegram for a number already decided not worth engaging with.
        if (!blockedNumberRepository.existsById(normalizedFrom)) {
            // 2026-08-16 live incident #2: resolveCustomerName -> MarketingContactsService
            // .resolveDisplayNames -> linkEngagementFor now reads CurrentBusinessContext.id()
            // (PR #381), but this webhook has no session to have populated it — every call here
            // threw IllegalStateException, which propagated uncaught and killed the rest of this
            // handler (the Telegram alert below, AND the branch-reply/flow-completion logic
            // further down — this was the actual root cause of the "5 reply never followed up on"
            // incident from earlier tonight too, not just the missing Telegram alert). businessId
            // is already resolved above; populate the context explicitly for this one call, same
            // established pattern every other background/webhook caller in this codebase uses.
            // The name is cosmetic: any failure resolving it must not cost us the alert or the
            // reply-flow logic below.
            String customerName = null;
            try {
                customerName = currentBusinessContext.runAsAndGet(businessId, () -> resolveCustomerName(from));
            } catch (RuntimeException e) {
                log.warn("Inbound SMS name lookup failed, alerting without a name: {}", e.toString());
            }
            boolean alerted = false;
            try {
                alerted = telegramService.sendInboundSmsAlert(businessId, from, customerName, body, logged.getAutomationKey(), websiteContext,
                        attachmentCount, media == null ? List.of() : media);
            } catch (RuntimeException e) {
                log.warn("Inbound SMS Telegram alert threw: {}", e.toString());
            }
            if (alerted) {
                messageLogService.markTelegramAlerted(logged.getId());
            }
        } else {
            messageLogService.markTelegramAlerted(logged.getId());
        }

        // The website's stock "I have a question" text, sent untouched by someone we have never
        // texted: an instant reply asks which service and when (see FirstContactAutoReplyService,
        // switchable on the automations page). After the staff alert so a failure here costs nothing.
        if (!isOptOut && pending.isEmpty() && !blockedNumberRepository.existsById(normalizedFrom)) {
            // Closed day: one "we are closed" reply per number, and then the website stock reply stays quiet.
            if (!closedTodayAutoReplyService.maybeReply(businessId, from)) {
                autoReplyService.maybeReply(businessId, from, body);
            }
        }

        // A STOP-style reply isn't a satisfaction-rating reply — the block above already stops
        // any branch reply this would otherwise trigger from ever actually sending, but skip the
        // branching/negative-feedback logic entirely rather than relying on that as a backstop.
        if (isOptOut) {
            // no-op, per the comment above
        } else if (pending.isPresent()) {
            SmsReplyFlow flow = pending.get();
            // 2026-08-27 live incident: a customer replying "10!" (meaning "better than your 1-5
            // max", not a low rating) used to get misread as negative — the old check was a bare
            // body.contains("5") for positive plus an independent "does the body contain any of
            // 1-4 anywhere" for the negative-feedback flag, so "10" tripped the low-rating check
            // (it contains a "1") while never satisfying the positive one (no literal "5"
            // character). Deriving both from the single highest standalone number in the reply
            // fixes that: "10", "100%", and "4.5"-style decimal replies (previously flagged BOTH
            // positive and negative-feedback at once, since the two checks weren't mutually
            // exclusive) now resolve to exactly one outcome. Spelled-out ratings ("Five", "ten out
            // of ten") are read too since 2026-10-05, see CheckoutReviewNumberWords.
            // 2026-09-14 live incident: a customer replying "Amazing as always" (Habiba, no digit
            // at all) got the checkout_review_negative apology — orElse(false) treated "no number
            // found" the same as "an explicit low rating", which is wrong specifically when the
            // reply is unambiguously positive in words. Fixed by making the outcome a genuine
            // three-way Optional<Boolean> instead of defaulting the unclear case to negative: a
            // reply with neither a number nor a recognizable positive/negation word sends no
            // auto-reply at all (owner's call — guessing wrong in either direction, a false
            // apology or a false "you loved it, leave us a review", is worse than staying quiet).
            // The Telegram alert above already fires unconditionally for every inbound reply, so
            // staff still see it and can follow up personally — nothing is silently dropped, only
            // the canned branch reply is skipped.
            Optional<Integer> highestNumber = highestStandaloneNumber(CheckoutReviewNumberWords.toDigits(body));
            Optional<Boolean> positive = highestNumber.isPresent()
                    ? Optional.of(highestNumber.get() >= 5)
                    : hasPositiveSentiment(body) ? Optional.of(true) : Optional.empty();
            if (highestNumber.map(n -> n >= 1 && n <= 4).orElse(false)) {
                logged.setNegativeFeedbackAt(Instant.now());
                messageLogService.save(logged);
            }
            if (positive.isEmpty()) {
                log.info("Checkout-review reply from {} (body=\"{}\") had no parseable rating and no "
                        + "clear sentiment — no auto-reply sent, flow {} completed silently (staff "
                        + "already notified via Telegram)", from, body, flow.getId());
                flow.setState(SmsReplyFlow.STATE_COMPLETED);
                replyFlowRepository.save(flow);
                return ResponseEntity.ok().build();
            }
            try {
                replyService.sendBranchReply(flow, positive.get());
                flow.setState(SmsReplyFlow.STATE_COMPLETED);
                replyFlowRepository.save(flow);
            } catch (RuntimeException e) {
                // 2026-08-16 live incident: 3 real "5" replies left their flow stuck in
                // AWAITING_REPLY with no branch reply ever sent and zero application-level log line
                // naming why — the previous version of this method let any exception here propagate
                // silently (as a bare 500 to Twilio). This is that log line. Recoverable via
                // POST /api/owner/settings/sms/reply-flows/{id}/retry once the cause is fixed.
                log.error("Checkout-review branch reply failed for flow {} ({}, positive={}) — flow "
                        + "left AWAITING_REPLY, recoverable via reply-flows/{}/retry",
                        flow.getId(), from, positive.get(), flow.getId(), e);
                throw e;
            }
        } else if (CheckoutReviewReplyService.AUTOMATION_KEY.equals(automationKey)) {
            // Same incident, the other half of "stuck with no evidence": a reply that looks exactly
            // like a checkout-review rating (it's the customer's most recent automation) but no
            // AWAITING_REPLY row exists for their number at all — this is the case actually observed
            // in the 2026-08-16 incident (flow rows were confirmed correctly AWAITING_REPLY minutes
            // to half an hour before the reply arrived, ruling out a timing race, yet this branch
            // was apparently still what ran). Previously silent; now visible.
            log.warn("Inbound SMS from {} (body=\"{}\") looks like a checkout-review reply but no "
                    + "AWAITING_REPLY flow was found for this number — the rating was never followed "
                    + "up on. Check sms_reply_flow for a row that should be AWAITING_REPLY but isn't.",
                    from, body);
        }
        return ResponseEntity.ok().build();
    }

    /** Best-effort given+family name for the Telegram alert header — null (not "—") when nothing
     * resolves, so the alert falls back to showing just the phone number instead of an empty
     * name. */
    private String resolveCustomerName(String phoneNumber) {
        MarketingContactsService.ContactNameInfo info = contactsService.resolveDisplayNames(java.util.List.of(phoneNumber)).get(phoneNumber);
        if (info == null || info.givenName() == null || info.givenName().isBlank()) return null;
        return info.familyName() == null || info.familyName().isBlank()
                ? info.givenName()
                : info.givenName() + " " + info.familyName();
    }

    private static final java.util.regex.Pattern STANDALONE_NUMBER = java.util.regex.Pattern.compile("\\b(\\d{1,3})\\b");

    /** Only a fallback for a reply with zero standalone digits (see highestNumber usage above) —
     * a reply that already has a number is always judged by that number instead, never by these
     * words. Deliberately short and unambiguous (no "good"/"fine"/"ok", which read as lukewarm,
     * not clearly positive) — a false "positive" here means a genuinely unhappy customer gets a
     * review-request link instead of the chance to tell us what went wrong. */
    private static final java.util.regex.Pattern POSITIVE_WORD = java.util.regex.Pattern.compile(
            "\\b(amazing|awesome|great|love(d)?|perfect|wonderful|fantastic|excellent)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Any of these anywhere in the reply suppresses the positive-word match entirely (no attempt
     * at proximity/scope — "not great honestly" and "honestly not great" must both stay negative,
     * same as the existing negativeBranchWithoutFive test fixture already relies on) — a wrongly
     * suppressed real positive just falls through to the existing safe default (ask what happened),
     * while a wrongly *kept* positive on a negated reply is the same class of bug this fix exists
     * to remove. "no" deliberately excluded — too often a filler/tag word ("no?", "no complaints")
     * unrelated to negating the adjective that follows it. */
    // "n't" gets its own alternative (trailing \b only, not \b(n't)\b) because a leading \b would
    // never match: in "wasn't"/"isn't"/"didn't" etc. the "n" is preceded by a word character (the
    // preceding letter of the verb stem), so there's no word boundary immediately before "n't" —
    // found via a real test failure (a fabricated "wasn't" test case) before this ever shipped.
    private static final java.util.regex.Pattern NEGATION_WORD = java.util.regex.Pattern.compile(
            "\\b(not|never)\\b|n't\\b", java.util.regex.Pattern.CASE_INSENSITIVE);

    static boolean hasPositiveSentiment(String body) {
        if (body == null || NEGATION_WORD.matcher(body).find()) {
            return false;
        }
        return POSITIVE_WORD.matcher(body).find();
    }

    /** The highest standalone number in the reply (word-boundary safe, so a number embedded in a
     * longer token — a phone-number fragment, "$50" — never counts), not just the first one found:
     * a "4.5"-style decimal reply is two separate standalone tokens (4 and 5) to this regex, and
     * taking the max reads it as the 5 the customer meant, not the 4. {@code empty} for a reply
     * with no standalone number at all. */
    static Optional<Integer> highestStandaloneNumber(String body) {
        var matcher = STANDALONE_NUMBER.matcher(body);
        Integer max = null;
        while (matcher.find()) {
            int n = Integer.parseInt(matcher.group(1));
            if (max == null || n > max) max = n;
        }
        return Optional.ofNullable(max);
    }
}
