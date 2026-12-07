package com.salonreview.square.webhook;

import com.salonreview.domain.Business;
import com.salonreview.domain.SmsReplyFlow;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.repo.SmsReplyFlowRepository;
import com.salonreview.sms.CheckoutReviewLinks;
import com.salonreview.sms.SameDayRebookingTriggerService;
import com.salonreview.sms.SmsMessageLogService;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import com.salonreview.util.PhoneNumbers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Turns a qualifying Square {@code payment.updated} event into a pending
 * {@code checkout_review_request} flow — see openspec/changes/sms-automations-hub design.md
 * D1/D2. Never throws back to the webhook controller: any failure here is logged and the event is
 * simply not actioned, matching this codebase's "never block, never throw" notifier convention.
 */
@Service
public class CheckoutReviewTriggerService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutReviewTriggerService.class);
    static final String AUTOMATION_KEY = "checkout_review_request";
    static final Duration SEND_DELAY = Duration.ofMinutes(2);
    /** DST-safe — always resolves to the salon's real local midnight, not a fixed UTC offset. Same
     * zone every other scheduler in this package uses. */
    private static final ZoneId SALON_ZONE = ZoneId.of("America/Los_Angeles");

    private final SquareClientProvider squareClientProvider;
    private final SmsReplyFlowRepository repository;
    private final SameDayRebookingTriggerService rebookingTrigger;
    private final SmsMessageLogService messageLogService;
    private final BusinessRepository businessRepository;

    public CheckoutReviewTriggerService(SquareClientProvider squareClientProvider,
                                         SmsReplyFlowRepository repository,
                                         SameDayRebookingTriggerService rebookingTrigger,
                                         SmsMessageLogService messageLogService,
                                         BusinessRepository businessRepository) {
        this.squareClientProvider = squareClientProvider;
        this.repository = repository;
        this.rebookingTrigger = rebookingTrigger;
        this.messageLogService = messageLogService;
        this.businessRepository = businessRepository;
    }

    /** {@code businessId} is resolved by the caller ({@link
     * com.salonreview.square.webhook.SquareWebhookController} — Business A's legacy route via
     * {@code legacySmsBusiness()}, every other business's real per-business route via its own
     * webhook signature key, Phase 3.6) — this service itself has no opinion on how that
     * resolution happened, it just acts on whichever business the caller already verified. */
    public void handlePaymentUpdated(Long businessId, SquareWebhookEvent.Payment payment) {
        try {
            if (payment == null || !"COMPLETED".equals(payment.status()) || payment.orderId() == null) {
                return;
            }
            if (repository.existsBySquarePaymentId(payment.id())) {
                return; // Square redelivered an event we already enqueued a flow for
            }

            // 2026-10-12 owner report (business 2): a client who paid the $100 online deposit for a
            // future Color Booster got "how did we do?" with no visit. The booking sites
            // (salonLandings pmu_service) charge deposits as order-less payments noted
            // "Deposit for <service> (booking <id>)"; Square then files them under source "Reporting",
            // which the Invoices check below doesn't catch. 6 such texts went out 2026-09-21..10-12.
            if (isSiteDeposit(payment)) {
                log.info("Checkout-review/same-day-rebooking triggers skipped for payment {}: online booking deposit, not a visit", payment.id());
                return;
            }
            SquareClient square = squareClientProvider.forBusiness(businessId);
            Optional<SquareClient.Order> order = square.orderById(payment.orderId());
            if (order.isEmpty()) {
                log.warn("Checkout-review trigger: order {} not found for payment {}", payment.orderId(), payment.id());
                return;
            }
            // 2026-09-23 live incident: two real customers (owner-confirmed) paid a deposit via a
            // Square Invoice and never actually visited, but both still got a checkout_review_request
            // "how was your visit" text and were queued for the same-day-rebooking discount below —
            // this order source check (separate from Order itself, see SquareClient#orderSourceName's
            // own doc) skips both for any order Square attributes to its Invoices product. Placed
            // before the BOOKING-fulfillment discussion right below on purpose: that comment explains
            // why a *booking link* isn't a safe exclusion signal, this one is a different, narrower
            // signal (Invoices specifically) that the 2026-08-17 investigation's own 99-order sample
            // happened not to contain any real example of.
            if (square.orderSourceName(payment.orderId()).map(name -> "Invoices".equalsIgnoreCase(name)).orElse(false)) {
                log.info("Checkout-review/same-day-rebooking triggers skipped for payment {} — order source is Invoices (a deposit/balance payment, not an in-salon checkout)",
                        payment.id());
                return;
            }
            // 2026-08-17 live incident: design.md D2 originally excluded any order with a
            // fulfillments[].type == "BOOKING" here, on the assumption that meant "an online
            // prepaid booking, not an in-salon checkout" (see the removed SquareClient
            // .isBookingLinked). Checked against 99 real completed orders from this account's own
            // Square history: 27 of them were BOOKING-linked AND source.name == "Point of Sale" —
            // i.e. an ordinary in-salon checkout for a customer who simply had an appointment on
            // the books, which is true of nearly every visit here. Zero orders in that sample had
            // any source value resembling an actual online-prepay flow. The filter was silently
            // discarding roughly a third of all real in-salon checkouts since this automation
            // launched. Removed rather than replaced with a source.name-based filter, since there's
            // no real example in this account's data of what actually needs excluding — see this
            // commit's message for the full investigation.

            String customerId = order.get().customerId();
            if (customerId == null) {
                return; // no customer on the order at all — nothing to text
            }
            // 2026-11 owner report (business 2): a client who prepaid for a procedure days later
            // (no "Deposit for" note, not an Invoice) got "how did we do? You were with ..." with no visit.
            // No accepted booking today but one still ahead means this payment is not a checkout.
            if (isPrepaidForFutureVisit(square, customerId)) {
                log.info("Checkout-review/same-day-rebooking triggers skipped for payment {}: customer has no booking today but one ahead (prepaid, not a visit)",
                        payment.id());
                return;
            }
            // Normalized to E.164 here — Square's own Customer.phoneNumber() returns whatever
            // format was on file (often not E.164), and Twilio's inbound webhook always sends
            // E.164. Without normalizing at this one root-cause write point, the same customer's
            // texts silently split into two "different" threads on the Messages page — see
            // PhoneNumbers' own doc comment.
            String phoneNumber = PhoneNumbers.normalize(square.customerPhone(customerId));
            if (phoneNumber == null) {
                return; // genuinely anonymous walk-in with no phone on file — silent skip, see D2
            }
            // Given name only, deliberately — this feeds "Hi {name}," greetings on both automations
            // triggered below, and a greeting should never read "Hi Jane Smith," (see
            // com.salonreview.square.SquareClient#customerGivenNames' own doc comment).
            String customerName = square.customerGivenNames(List.of(customerId)).get(customerId);

            // Once this phone number has clicked through *all three* reply-branch link types at
            // least once each — a Google review, a Yelp review, and the private feedback form —
            // they've given us everything this automation is for. Repeatedly asking a customer
            // who's already covered all three reads as spammy rather than as care, so stop asking
            // permanently once every flag is set (mirrors SameDayRebookingScheduler's own
            // permanent-exclusion-on-prior-behavior pattern for negative feedback). Doesn't affect
            // the independent same-day-rebooking trigger below — that's a different automation.
            //
            // The row is still saved either way (just straight to COMPLETED, which
            // SmsReplyFlowScheduler never picks up for sending — see its own
            // findByStateAndSendDueAtBefore(AWAITING_SEND, ...) query) rather than skipped
            // entirely, so the existsBySquarePaymentId redelivery guard above keeps working for
            // this payment on a Square retry, and there's still a visible audit row for why no ask
            // went out.
            // A business whose Google-review/Yelp-review/feedback-form URLs haven't all been set
            // yet gets no checkout_review_request flow at all, rather than one whose reply
            // eventually resolves to a dead short link — see CheckoutReviewLinks and
            // Business#getGoogleReviewUrl.
            Business business = businessRepository.findById(businessId).orElse(null);
            boolean reviewLinksConfigured = business != null
                    && isSet(business.getGoogleReviewUrl()) && isSet(business.getYelpReviewUrl())
                    && isSet(business.getFeedbackFormUrl());
            if (!reviewLinksConfigured) {
                log.info("Checkout-review flow skipped for business {} — Google review/Yelp review/feedback form URL not configured yet", businessId);
            } else if (alreadyAskedToday(businessId, phoneNumber)) {
                // Found live 2026-08-27: a customer paying for herself and a family member on the
                // same visit produces two distinct, real Square payments (different payment id
                // each) within a minute of each other — the payment-id dedup above correctly
                // treats them as two separate events, but the customer only needs to be asked
                // about "the visit" once. See SmsReplyFlowRepository's own doc on this method.
                log.info("Checkout-review flow skipped for {} — already asked once today (payment {} is a separate checkout on the same visit)",
                        phoneNumber, payment.id());
            } else {
                // While Google reviews are paused the ladder is Yelp, then the feedback form: a Google click does not count.
                boolean hasCoveredAllReviewChannels =
                        (CheckoutReviewLinks.yelpFirst(business)
                                || messageLogService.hasClickedLinkTarget(businessId, phoneNumber, CheckoutReviewLinks.GOOGLE_REVIEW_TARGET))
                                && messageLogService.hasClickedLinkTarget(businessId, phoneNumber, CheckoutReviewLinks.YELP_REVIEW_TARGET)
                                && messageLogService.hasClickedLinkTarget(businessId, phoneNumber, CheckoutReviewLinks.FEEDBACK_FORM_TARGET);
                repository.save(SmsReplyFlow.builder()
                        .businessId(businessId)
                        .automationKey(AUTOMATION_KEY)
                        .phoneNumber(phoneNumber)
                        .customerName(customerName)
                        .state(hasCoveredAllReviewChannels ? SmsReplyFlow.STATE_COMPLETED : SmsReplyFlow.STATE_AWAITING_SEND)
                        .squarePaymentId(payment.id())
                        .squareCustomerId(customerId)
                        .sendDueAt(Instant.now().plus(SEND_DELAY))
                        .build());
            }

            // A second, independent send off the same qualifying event — see
            // openspec/changes/same-day-rebooking-discount design.md D1. Reuses the values
            // already resolved above rather than re-hitting Square.
            rebookingTrigger.enqueue(businessId, payment.id(), customerId, phoneNumber, customerName);
        } catch (Exception e) {
            log.warn("Checkout-review trigger failed for payment {} (event ignored): {}",
                    payment == null ? null : payment.id(), e.getMessage());
        }
    }

    private static final java.time.Duration PREPAID_MIN_LEAD = java.time.Duration.ofHours(3);

    /** True when the customer has an ACCEPTED booking starting later than {@link #PREPAID_MIN_LEAD} from now
     * and none starting today (salon time). A failed lookup counts as "not prepaid" (previous behaviour). */
    boolean isPrepaidForFutureVisit(SquareClient square, String customerId) {
        try {
            Instant now = Instant.now();
            java.time.LocalDate today = now.atZone(SALON_ZONE).toLocalDate();
            boolean futureAhead = false;
            for (SquareClient.Booking b : square.bookingsForCustomer(customerId, now.minus(java.time.Duration.ofDays(1)))) {
                if (b.startAt() == null || !"ACCEPTED".equals(b.status())) continue;
                Instant start = Instant.parse(b.startAt());
                if (start.atZone(SALON_ZONE).toLocalDate().equals(today)) return false;
                if (start.isAfter(now.plus(PREPAID_MIN_LEAD))) futureAhead = true;
            }
            return futureAhead;
        } catch (Exception e) {
            log.warn("Prepaid check failed for customer {} (treated as a visit): {}", customerId, e.getMessage());
            return false;
        }
    }

    private boolean alreadyAskedToday(Long businessId, String phoneNumber) {
        Instant startOfToday = ZonedDateTime.now(SALON_ZONE).toLocalDate().atStartOfDay(SALON_ZONE).toInstant();
        return repository.existsByBusinessIdAndPhoneNumberAndAutomationKeyAndCreatedAtAfter(
                businessId, phoneNumber, AUTOMATION_KEY, startOfToday);
    }

    static boolean isSiteDeposit(SquareWebhookEvent.Payment payment) {
        return payment.note() != null && payment.note().trim().startsWith("Deposit for ");
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
