package com.salonreview.domain;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * One row per outbound send attempt (sent or not) and per inbound message received on the SMS
 * number — the full activity log the {@code /owner/automations} hub reads from (see V52,
 * openspec/changes/sms-automations-hub). {@code readAt} is only ever set on {@code INBOUND} rows —
 * an inbound message that doesn't match any automation still needs to visibly demand attention,
 * the same way an unread email would (design.md D9).
 */
@Entity
@Table(name = "sms_message")
@Getter @Setter
@NoArgsConstructor @AllArgsConstructor @Builder
public class SmsMessage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "business_id", nullable = false)
    private Long businessId;

    @Column(name = "direction", nullable = false)
    private String direction; // "OUTBOUND" | "INBOUND"

    @Column(name = "automation_key")
    private String automationKey;

    @Column(name = "phone_number", nullable = false)
    private String phoneNumber;

    @Column(name = "template_key")
    private String templateKey;

    @Column(name = "body", nullable = false)
    private String body;

    @Column(name = "twilio_message_sid")
    private String twilioMessageSid;

    @Column(name = "status", nullable = false)
    private String status; // "SENT" | "NOT_SENT" | "RECEIVED"

    @Column(name = "reason")
    private String reason;

    @Column(name = "link_target")
    private String linkTarget; // "GOOGLE_REVIEW" | "FEEDBACK_FORM"

    /** Opaque short-link token for messages carrying a click-tracked {@code /r/{token}} link —
     * see V53, design.md D6. {@code null} for messages with no link. */
    @Column(name = "click_token")
    private String clickToken;

    @Column(name = "clicked_at")
    private Instant clickedAt;

    @Column(name = "read_at")
    private Instant readAt;

    /** When a person last marked this text unread by hand: {@code markThreadRead} leaves it alone for a short
     * grace period, so a screen that still shows the thread cannot undo the flag a moment later. */
    @Column(name = "manual_unread_at")
    private Instant manualUnreadAt;

    /** When the Telegram alert for this INBOUND message was confirmed sent (or deliberately
     * skipped for a blocked number); a null here after a couple of minutes means the alert was
     * lost and {@code InboundSmsAlertSweeper} re-sends it. */
    @Column(name = "telegram_alerted_at")
    private Instant telegramAlertedAt;

    /** Twilio's delivery-status callback for this send — "queued" | "sending" | "sent" |
     * "delivered" | "undelivered" | "failed" — distinct from {@link #status}, which only ever
     * reflects whether *our* API call to Twilio succeeded, not what happened to the message
     * afterward. {@code null} until the callback arrives (or forever, for INBOUND rows and any
     * OUTBOUND row sent before this tracking existed). */
    @Column(name = "delivery_status")
    private String deliveryStatus;

    @Column(name = "delivery_error_code")
    private String deliveryErrorCode;

    /** Human-readable translation of {@link #deliveryErrorCode} — see
     * {@code SmsMessageLogService}'s error-code lookup. */
    @Column(name = "delivery_error_message")
    private String deliveryErrorMessage;

    @Column(name = "delivery_updated_at")
    private Instant deliveryUpdatedAt;

    /** Set once {@code SmsDeliveryReconciler} has handled this row after no status callback arrived. */
    @Column(name = "stuck_alerted_at")
    private Instant stuckAlertedAt;

    /** Set on this INBOUND row when the customer's reply to the checkout-review-request
     * automation contains a low (1-4) digit rating — see {@code TwilioInboundSmsController}.
     * Once set for any message from a phone number, that number is permanently excluded from the
     * same-day-rebooking win-back nudge ({@code SameDayRebookingScheduler}) and flagged in the
     * manager conversation view. {@code null} for every other message. */
    @Column(name = "negative_feedback_at")
    private Instant negativeFeedbackAt;

    /** The {@link SmsReplyFlow} this INBOUND row is a reply to, if it answered a {@code
     * checkout_review_request} flow — {@code null} for every OUTBOUND row and for any INBOUND row
     * that didn't match a pending flow. Backs the {@code /owner/reviews} dashboard's join back to
     * {@link SmsReplyFlow#getProviderId()}. */
    @Column(name = "reply_flow_id")
    private Long replyFlowId;

    /** The 1-5 star rating parsed from this INBOUND row's body, if it's a reply to a {@code
     * checkout_review_request} flow and actually contains a standalone digit 1-5 — {@code null}
     * for a reply with no digit at all (still a real review, just unrated) or any unrelated
     * message. See {@code CheckoutReviewRatingParser}. */
    @Column(name = "rating")
    private Integer rating;

    /** The app_user who typed this manual reply; null for automations and rows older than V218. */
    @Column(name = "sent_by_user_id")
    private Long sentByUserId;

    @Column(name = "created_at", nullable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();
}
