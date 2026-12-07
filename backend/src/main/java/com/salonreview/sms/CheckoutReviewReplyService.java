package com.salonreview.sms;

import com.salonreview.domain.Business;
import com.salonreview.domain.SmsMessage;
import com.salonreview.domain.SmsReplyFlow;
import com.salonreview.domain.TwilioSmsConfig;
import com.salonreview.repo.BusinessRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;

/**
 * Sends the checkout-review-request automation's branch replies — positive replies escalate
 * through three rungs (Google review link, then Yelp review link once Google's already been
 * clicked, then the private feedback-form link once both have); negative replies get a plain ask
 * to reply with what happened, no link. See openspec/changes/sms-automations-hub design.md D4/D6.
 *
 * <p>Deliberately bypasses {@link TwilioSmsService#sendTemplated} and
 * {@link SmsTemplateRegistry}: the two positive-branch messages must contain a self-referencing
 * short link (an opaque {@link ClickTokens}-generated token, not the row's own id — see design.md
 * D6), generated up front and reserved on a placeholder row before the real body is rendered and
 * the row updated once the send outcome is known. The negative branch carries no link (see
 * {@code checkout_review_negative}'s catalog doc), so it skips the click-token reservation
 * entirely. Every branch's template is TRANSACTIONAL (see design.md D5) and sent unconditionally
 * once a flow reaches {@code AWAITING_REPLY} — disabling the automation only stops *new* flows
 * from being enqueued, it doesn't leave an already-replying customer hanging (see tasks.md 10.4).
 */
@Service
public class CheckoutReviewReplyService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutReviewReplyService.class);
    static final String AUTOMATION_KEY = "checkout_review_request";

    /** A reply that goes out the instant a customer's rating digit arrives reads as an obvious
     * bot, not a person on the other end — this small, deliberate pause is enough to break that
     * impression without the customer noticing an actual wait (see owner feedback). */
    static final Duration REPLY_DELAY = Duration.ofSeconds(3);

    private final SmsMessageLogService messageLogService;
    private final TwilioSmsConfigService configService;
    private final TwilioSmsClient client;
    private final SmsMessageTemplateService templateService;
    private final String publicBaseUrl;
    private final TaskScheduler taskScheduler;
    private final BusinessRepository businessRepository;

    public CheckoutReviewReplyService(SmsMessageLogService messageLogService, TwilioSmsConfigService configService,
                                       TwilioSmsClient client, SmsMessageTemplateService templateService,
                                       @Value("${app.public-base-url}") String publicBaseUrl,
                                       TaskScheduler taskScheduler, BusinessRepository businessRepository) {
        this.messageLogService = messageLogService;
        this.configService = configService;
        this.client = client;
        this.templateService = templateService;
        this.publicBaseUrl = publicBaseUrl;
        this.taskScheduler = taskScheduler;
        this.businessRepository = businessRepository;
    }

    /** Reserves the row and renders the body immediately (cheap, no external calls), but delays
     * the actual Twilio send by {@link #REPLY_DELAY} — see that constant's own doc for why. */
    public void sendBranchReply(SmsReplyFlow flow, boolean positive) {
        // Three-rung escalation for a 5-star reply: Google review first; once that link's already
        // been clicked, Yelp review; once *both* have been clicked, the private feedback form
        // instead of asking for a third public review — that reads as spammy to the customer and
        // to the review platforms' own quality checks. Each check only runs once the prior rung is
        // already confirmed clicked (clickedYelp is only ever evaluated when clickedGoogle is
        // true), matching the ladder's own order.
        Business business = businessRepository.findById(flow.getBusinessId()).orElse(null);
        // Google reviews paused (see Business#reviewYelpFirstUntil): Yelp first, then the private feedback form.
        boolean yelpFirst = positive && CheckoutReviewLinks.yelpFirst(business);
        boolean clickedYelpFirst = yelpFirst
                && messageLogService.hasClickedLinkTarget(flow.getBusinessId(), flow.getPhoneNumber(), CheckoutReviewLinks.YELP_REVIEW_TARGET);
        boolean clickedGoogle = positive && !yelpFirst
                && messageLogService.hasClickedLinkTarget(flow.getBusinessId(), flow.getPhoneNumber(), CheckoutReviewLinks.GOOGLE_REVIEW_TARGET);
        boolean clickedYelp = clickedGoogle
                && messageLogService.hasClickedLinkTarget(flow.getBusinessId(), flow.getPhoneNumber(), CheckoutReviewLinks.YELP_REVIEW_TARGET);

        String templateKey = !positive ? "checkout_review_negative"
                : yelpFirst ? (clickedYelpFirst ? "checkout_review_positive_yelpdone" : yelpAskTemplateKey(flow.getPhoneNumber()))
                : !clickedGoogle ? googleAskTemplateKey(flow.getPhoneNumber())
                : !clickedYelp ? "checkout_review_positive_yelp"
                : "checkout_review_positive_repeat";

        String sender = configService.get(flow.getBusinessId()).getSenderName();
        String businessName = business == null ? "" : business.getName();

        SmsMessage reserved;
        String body;
        if (positive) {
            // Google / Yelp / feedback-form link — see class doc on why these branches still need
            // a self-referencing click-tracked short link and the negative branch below doesn't.
            String linkTarget = yelpFirst
                    ? (clickedYelpFirst ? CheckoutReviewLinks.FEEDBACK_FORM_TARGET : CheckoutReviewLinks.YELP_REVIEW_TARGET)
                    : !clickedGoogle ? CheckoutReviewLinks.GOOGLE_REVIEW_TARGET
                    : !clickedYelp ? CheckoutReviewLinks.YELP_REVIEW_TARGET
                    : CheckoutReviewLinks.FEEDBACK_FORM_TARGET;
            String clickToken = messageLogService.generateUniqueClickToken();
            reserved = messageLogService.logOutboundWithLink(
                    flow.getBusinessId(), templateKey, AUTOMATION_KEY, flow.getPhoneNumber(),
                    "", false, "pending", null, linkTarget, clickToken);
            String shortLink = shortLink(flow.getBusinessId(), clickToken);
            body = templateService.render(flow.getBusinessId(), templateKey, flow.getPhoneNumber(),
                    java.util.Map.of("link", shortLink, "sender", sender, "businessName", businessName));
        } else {
            // No link — a low rating gets a plain ask to reply and say what happened, handled
            // directly in the conversation rather than routed to a Google Form (see
            // checkout_review_negative's own catalog doc for why). No click-token reservation
            // needed since there's no short link for this branch to carry.
            reserved = messageLogService.logOutbound(
                    flow.getBusinessId(), templateKey, AUTOMATION_KEY, flow.getPhoneNumber(), "", false, "pending", null);
            body = templateService.render(flow.getBusinessId(), templateKey, flow.getPhoneNumber(),
                    java.util.Map.of("sender", sender, "businessName", businessName));
        }

        taskScheduler.schedule(() -> sendNow(flow, reserved, body), Instant.now().plus(REPLY_DELAY));
    }

    /** A/B test of the Google-review ask (growth plan AI.7, started 2026-10-08): half of all phones
     * get {@code checkout_review_positive_detail}, which also asks to mention the service. Keyed
     * on the phone number so a regular always stays in the same arm; String#hashCode is fixed by
     * the Java spec, so the split survives restarts and deploys. Compare the arms by
     * sms_message.template_key: sent vs. clicked_at. */
    static String googleAskTemplateKey(String phoneNumber) {
        return Math.floorMod(String.valueOf(phoneNumber).hashCode(), 2) == 1
                ? "checkout_review_positive_detail" : "checkout_review_positive";
    }

    /** The Yelp-first ask (Google reviews paused) keeps the same two-arm split as the Google ask. */
    static String yelpAskTemplateKey(String phoneNumber) {
        return Math.floorMod(String.valueOf(phoneNumber).hashCode(), 2) == 1
                ? "checkout_review_positive_yelpfirst_detail" : "checkout_review_positive_yelpfirst";
    }

    private void sendNow(SmsReplyFlow flow, SmsMessage reserved, String body) {
        TwilioSmsConfig config = configService.get(flow.getBusinessId());
        if (!config.isConfigured()) {
            log.info("Checkout-review branch reply skipped — Twilio credentials not configured");
            updateReserved(reserved, body, false, "not_configured", null);
            return;
        }
        try {
            String twilioMessageSid = client.send(config, flow.getPhoneNumber(), body);
            updateReserved(reserved, body, true, null, twilioMessageSid);
            // The positive branch answered the rating on its own, so the client's short reply needs no person to read it.
            if (reserved.getTemplateKey() != null && reserved.getTemplateKey().startsWith("checkout_review_positive")) {
                messageLogService.markFlowReplyRead(flow.getId(), flow.getPhoneNumber());
            }
        } catch (Exception e) {
            log.warn("Checkout-review branch reply send failed (caller unaffected): {}", e.getMessage());
            messageLogService.recordSendFailure(reserved, e);
        }
    }

    private void updateReserved(SmsMessage reserved, String body, boolean sent, String reason, String twilioMessageSid) {
        reserved.setBody(body);
        reserved.setStatus(sent ? "SENT" : "NOT_SENT");
        reserved.setReason(reason);
        reserved.setTwilioMessageSid(twilioMessageSid);
        messageLogService.save(reserved);
    }

    private ShortLinkHosts shortLinkHosts;

    /** Per-business short-link host (ShortLinkHosts); unset in hand-built tests, which keep the
     * default public base URL. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setShortLinkHosts(ShortLinkHosts shortLinkHosts) {
        this.shortLinkHosts = shortLinkHosts;
    }

    private String shortLink(Long businessId, String token) {
        return shortLinkHosts == null ? publicBaseUrl + "/r/" + token : shortLinkHosts.shortLink(businessId, token);
    }
}
