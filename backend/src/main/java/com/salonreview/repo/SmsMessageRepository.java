package com.salonreview.repo;

import com.salonreview.domain.SmsMessage;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SmsMessageRepository extends JpaRepository<SmsMessage, Long> {

    boolean existsByBusinessIdAndPhoneNumberAndDirectionAndStatus(
            Long businessId, String phoneNumber, String direction, String status);

    boolean existsByBusinessIdAndPhoneNumberAndDirectionAndAutomationKeyAndStatusAndCreatedAtAfter(
            Long businessId, String phoneNumber, String direction, String automationKey, String status, Instant after);

    boolean existsByBusinessIdAndPhoneNumberAndDirectionAndStatusAndBodyAndCreatedAtAfter(
            Long businessId, String phoneNumber, String direction, String status, String body, Instant after);

    @Query("SELECT m FROM SmsMessage m WHERE m.direction = 'INBOUND' AND m.telegramAlertedAt IS NULL "
            + "AND m.createdAt < :before AND m.createdAt > :after ORDER BY m.id")
    List<SmsMessage> findUnalertedInbound(@Param("before") Instant before, @Param("after") Instant after);

    @Modifying
    @Query("UPDATE SmsMessage m SET m.telegramAlertedAt = :at WHERE m.id = :id AND m.telegramAlertedAt IS NULL")
    int markTelegramAlerted(@Param("id") Long id, @Param("at") Instant at);

    /** One row per distinct phone number this salon has ever texted with, most-recent-message-
     * first — backs the manager conversation view's contact list (see
     * openspec/changes/lead-followup-and-manager-inbox design.md D8). */
    interface ConversationSummaryProjection {
        String getPhoneNumber();
        Instant getLastMessageAt();
        String getLastMessageBody();
        String getLastMessageDirection();
        Long getUnreadCount();
        /** Twilio delivery status of the last message, if it was OUTBOUND and a delivery-status
         * callback has arrived — {@code null} otherwise. Lets the contact list flag "the most
         * recent message never reached this customer" without opening the thread. */
        String getLastMessageDeliveryStatus();
        String getLastMessageDeliveryErrorMessage();
        /** Whether this phone number has *ever* left a low-rating reply, not just on the last
         * message — this is a permanent flag, so it stays true even once the conversation moves
         * on to friendlier messages. See {@code SmsMessage#negativeFeedbackAt}. */
        boolean getHasNegativeFeedback();
        /** {@code SMS} or {@code EMAIL}: the channel of the last message. */
        String getLastMessageChannel();
    }

    /** Shared by all three conversation-summary queries below: a phone number's most recent
     * activity across *both* channels, not just {@code sms_message}. Found live 2026-08-27 — a
     * customer whose only new activity was an evening win-back email follow-up (see
     * {@code WinbackEmailFallbackScheduler}) never moved to the top of the conversation list,
     * since the old query only ever looked at {@code sms_message.created_at}. The email's own body
     * can't be shown as a preview snippet (it's a full HTML document, not a text message), so it
     * gets a synthetic one instead — same "something to show, not the raw payload" reasoning
     * {@link com.salonreview.web.SmsActivityController.EmailFollowUpDto} already applies to the
     * per-message thread annotation. Deliberately excludes {@code SKIPPED_*}/{@code SEND_FAILED}
     * rows and open/click timestamps — only a real send counts as new "activity" here, matching how
     * an SMS being clicked never bumps the conversation either (only new sends/replies do). */
    String LATEST_ACTIVITY_SQL = """
                SELECT DISTINCT ON (phone_number) phone_number, last_message_at, last_message_body,
                       last_message_direction, last_message_delivery_status, last_message_delivery_error_message,
                       last_message_channel
                FROM (
                    SELECT phone_number, created_at AS last_message_at, body AS last_message_body,
                           direction AS last_message_direction,
                           delivery_status AS last_message_delivery_status,
                           delivery_error_message AS last_message_delivery_error_message,
                           'SMS' AS last_message_channel
                    FROM sms_message
                    WHERE business_id = :businessId
                    UNION ALL
                    SELECT sm.phone_number, wes.created_at AS last_message_at,
                           '📧 Sent a follow-up email' AS last_message_body,
                           'OUTBOUND' AS last_message_direction,
                           NULL AS last_message_delivery_status,
                           NULL AS last_message_delivery_error_message,
                           'EMAIL' AS last_message_channel
                    FROM winback_email_send wes
                    JOIN sms_message sm ON sm.id = wes.sms_message_id
                    WHERE wes.business_id = :businessId AND wes.state = 'SENT'
                    UNION ALL
                    SELECT thread_key AS phone_number, created_at AS last_message_at,
                           CASE WHEN subject = '' THEN left(body_text, 160) ELSE subject END AS last_message_body,
                           CASE WHEN direction = 'IN' THEN 'INBOUND' ELSE 'OUTBOUND' END AS last_message_direction,
                           CASE WHEN status = 'FAILED' THEN 'failed' END AS last_message_delivery_status,
                           error AS last_message_delivery_error_message,
                           'EMAIL' AS last_message_channel
                    FROM email_message
                    WHERE business_id = :businessId
                ) combined
                ORDER BY phone_number, last_message_at DESC
            """;

    @Query(value = """
            SELECT latest.phone_number AS phoneNumber,
                   latest.last_message_at AS lastMessageAt,
                   latest.last_message_body AS lastMessageBody,
                   latest.last_message_direction AS lastMessageDirection,
                   COALESCE(unread.unread_count, 0) AS unreadCount,
                   latest.last_message_delivery_status AS lastMessageDeliveryStatus,
                   latest.last_message_delivery_error_message AS lastMessageDeliveryErrorMessage,
                   COALESCE(negative.has_negative_feedback, false) AS hasNegativeFeedback,
                   latest.last_message_channel AS lastMessageChannel
            FROM (""" + LATEST_ACTIVITY_SQL + """
            ) latest
            LEFT JOIN (
                SELECT phone_number, COUNT(*) AS unread_count
                FROM (
                    SELECT phone_number FROM sms_message
                    WHERE business_id = :businessId AND direction = 'INBOUND' AND read_at IS NULL
                    UNION ALL
                    SELECT thread_key FROM email_message
                    WHERE business_id = :businessId AND direction = 'IN' AND read_at IS NULL
                ) u
                GROUP BY phone_number
            ) unread ON unread.phone_number = latest.phone_number
            LEFT JOIN (
                SELECT phone_number, true AS has_negative_feedback
                FROM sms_message
                WHERE business_id = :businessId AND negative_feedback_at IS NOT NULL
                GROUP BY phone_number
            ) negative ON negative.phone_number = latest.phone_number
            ORDER BY latest.last_message_at DESC
            """, nativeQuery = true)
    List<ConversationSummaryProjection> conversationSummaries(@Param("businessId") Long businessId);

    /** Cursor-paginated form of {@link #conversationSummaries}. */
    @Query(value = """
            SELECT latest.phone_number AS phoneNumber,
                   latest.last_message_at AS lastMessageAt,
                   latest.last_message_body AS lastMessageBody,
                   latest.last_message_direction AS lastMessageDirection,
                   COALESCE(unread.unread_count, 0) AS unreadCount,
                   latest.last_message_delivery_status AS lastMessageDeliveryStatus,
                   latest.last_message_delivery_error_message AS lastMessageDeliveryErrorMessage,
                   COALESCE(negative.has_negative_feedback, false) AS hasNegativeFeedback,
                   latest.last_message_channel AS lastMessageChannel
            FROM (""" + LATEST_ACTIVITY_SQL + """
            ) latest
            LEFT JOIN (
                SELECT phone_number, COUNT(*) AS unread_count
                FROM (
                    SELECT phone_number FROM sms_message
                    WHERE business_id = :businessId AND direction = 'INBOUND' AND read_at IS NULL
                    UNION ALL
                    SELECT thread_key FROM email_message
                    WHERE business_id = :businessId AND direction = 'IN' AND read_at IS NULL
                ) u
                GROUP BY phone_number
            ) unread ON unread.phone_number = latest.phone_number
            LEFT JOIN (
                SELECT phone_number, true AS has_negative_feedback
                FROM sms_message
                WHERE business_id = :businessId AND negative_feedback_at IS NOT NULL
                GROUP BY phone_number
            ) negative ON negative.phone_number = latest.phone_number
            WHERE (CAST(:cursor AS timestamptz) IS NULL OR latest.last_message_at < CAST(:cursor AS timestamptz))
              AND (:unreadOnly = false OR COALESCE(unread.unread_count, 0) > 0)
            ORDER BY latest.last_message_at DESC
            LIMIT :limit
            """, nativeQuery = true)
    List<ConversationSummaryProjection> conversationSummariesPage(@Param("businessId") Long businessId,
                                                                    @Param("cursor") Instant cursor,
                                                                    @Param("limit") int limit,
                                                                    @Param("unreadOnly") boolean unreadOnly);

    /** Single-conversation form of {@link #conversationSummaries}, for one phone number. Empty
     * when this phone number has no messages at all for this business. */
    @Query(value = """
            SELECT latest.phone_number AS phoneNumber,
                   latest.last_message_at AS lastMessageAt,
                   latest.last_message_body AS lastMessageBody,
                   latest.last_message_direction AS lastMessageDirection,
                   COALESCE(unread.unread_count, 0) AS unreadCount,
                   latest.last_message_delivery_status AS lastMessageDeliveryStatus,
                   latest.last_message_delivery_error_message AS lastMessageDeliveryErrorMessage,
                   COALESCE(negative.has_negative_feedback, false) AS hasNegativeFeedback,
                   latest.last_message_channel AS lastMessageChannel
            FROM (
                SELECT phone_number, last_message_at, last_message_body, last_message_direction,
                       last_message_delivery_status, last_message_delivery_error_message, last_message_channel
                FROM (""" + LATEST_ACTIVITY_SQL + """
                ) all_phones
                WHERE phone_number = :phoneNumber
            ) latest
            LEFT JOIN (
                SELECT phone_number, COUNT(*) AS unread_count
                FROM (
                    SELECT phone_number FROM sms_message
                    WHERE business_id = :businessId AND direction = 'INBOUND' AND read_at IS NULL AND phone_number = :phoneNumber
                    UNION ALL
                    SELECT thread_key FROM email_message
                    WHERE business_id = :businessId AND direction = 'IN' AND read_at IS NULL AND thread_key = :phoneNumber
                ) u
                GROUP BY phone_number
            ) unread ON unread.phone_number = latest.phone_number
            LEFT JOIN (
                SELECT phone_number, true AS has_negative_feedback
                FROM sms_message
                WHERE business_id = :businessId AND negative_feedback_at IS NOT NULL AND phone_number = :phoneNumber
                GROUP BY phone_number
            ) negative ON negative.phone_number = latest.phone_number
            """, nativeQuery = true)
    Optional<ConversationSummaryProjection> conversationSummaryForPhone(@Param("businessId") Long businessId,
                                                                          @Param("phoneNumber") String phoneNumber);

    /** Full chronological thread for one phone number, for one business — backs the manager
     * conversation view's selected-thread panel. */
    List<SmsMessage> findByBusinessIdAndPhoneNumberOrderByCreatedAtAsc(Long businessId, String phoneNumber);

    /** Most-recent-first outbound messages to this phone number, capped at 20, for one business —
     * used by {@code SmsReactionService} to match an inbound Apple tapback-over-SMS text against
     * the message it's reacting to. */
    List<SmsMessage> findTop20ByBusinessIdAndPhoneNumberAndDirectionOrderByCreatedAtDesc(
            Long businessId, String phoneNumber, String direction);

    /** The single most recent outbound message to this phone number, for one business, regardless
     * of automation — used by {@code TwilioInboundSmsController}'s reply-attribution fallback. */
    Optional<SmsMessage> findFirstByBusinessIdAndPhoneNumberAndDirectionOrderByCreatedAtDesc(
            Long businessId, String phoneNumber, String direction);

    /** Backs the click-tracked {@code /r/{token}} short link — see V53, design.md D6. Not
     * business-scoped: the token is globally unique and self-identifying (the row it resolves to
     * already carries its own business_id), same reasoning as {@code RagIngestionService}
     * deriving correctness from the row rather than needing an external business hint — see
     * {@code ShortLinkController}, a public unauthenticated endpoint with no business context of
     * its own to filter by. */
    Optional<SmsMessage> findByClickToken(String clickToken);

    /** Backs {@link com.salonreview.sms.TwilioStatusCallbackController} — matches an incoming
     * delivery-status callback back to the row it was sent from. Not business-scoped, same
     * reasoning as {@link #findByClickToken}: {@code twilio_message_sid} is Twilio's own globally
     * unique identifier, and the row it resolves to already carries its own business_id. */
    Optional<SmsMessage> findByTwilioMessageSid(String twilioMessageSid);

    /** Outbound rows Twilio accepted whose delivery status never moved past queued, for the
     * stuck-delivery reconciler. */
    @org.springframework.data.jpa.repository.Query("""
            select m from SmsMessage m
            where m.direction = 'OUTBOUND' and m.status = 'SENT' and m.twilioMessageSid is not null
              and m.createdAt < :olderThan and m.createdAt > :newerThan and m.stuckAlertedAt is null
              and (m.deliveryStatus is null or m.deliveryStatus in ('queued', 'sending', 'accepted'))
            order by m.createdAt
            """)
    List<SmsMessage> findStuckDeliveries(@org.springframework.data.repository.query.Param("olderThan") Instant olderThan,
                                         @org.springframework.data.repository.query.Param("newerThan") Instant newerThan,
                                         org.springframework.data.domain.Pageable page);

    boolean existsByBusinessIdAndPhoneNumberAndStatusInAndCreatedAtAfter(Long businessId, String phoneNumber,
                                                                         Collection<String> statuses, Instant after);

    /** Failed-messages list: sends Twilio rejected plus sends later reported undelivered/failed. */
    @org.springframework.data.jpa.repository.Query("""
            select m from SmsMessage m
            where m.businessId = :businessId and m.direction = 'OUTBOUND' and m.createdAt > :since
              and (m.deliveryStatus in ('failed', 'undelivered') or (m.status = 'NOT_SENT' and m.reason = 'send_failed'))
            order by m.createdAt desc
            """)
    List<SmsMessage> findFailedOutbound(@org.springframework.data.repository.query.Param("businessId") Long businessId,
                                        @org.springframework.data.repository.query.Param("since") Instant since,
                                        org.springframework.data.domain.Pageable page);

    /** Used to re-roll a freshly generated {@link com.salonreview.sms.ClickTokens} candidate on
     * the (extremely rare) chance it collides with one already in use — see design.md D6. Not
     * business-scoped: {@code click_token} must be globally unique across every business sharing
     * this table, not just unique within one business, or two businesses' tokens could collide on
     * the shared {@code /r/{token}} route. */
    boolean existsByClickToken(String clickToken);

    /** Whether this phone number has ever actually followed a click-tracked link to a given
     * target (e.g. {@code GOOGLE_REVIEW}), for one business — used by the checkout-review-request
     * automation to avoid asking a proven repeat reviewer for another public Google review every
     * time they rate 5 stars again (see {@code CheckoutReviewReplyService}). {@code phoneNumber}
     * must already be E.164-normalized. */
    boolean existsByBusinessIdAndPhoneNumberAndLinkTargetAndClickedAtIsNotNull(
            Long businessId, String phoneNumber, String linkTarget);

    /** Batch form of {@link #existsByBusinessIdAndPhoneNumberAndLinkTargetAndClickedAtIsNotNull} —
     * one query for every row on the manager conversation view's list page, not one query per
     * row. See {@code BlockedNumberRepository#findByPhoneNumberIn}'s own doc comment for the same
     * pattern. */
    @Query("SELECT DISTINCT m.phoneNumber FROM SmsMessage m "
            + "WHERE m.businessId = :businessId AND m.phoneNumber IN :phoneNumbers "
            + "AND m.linkTarget = :linkTarget AND m.clickedAt IS NOT NULL")
    List<String> findPhoneNumbersWithClickedLinkTarget(@Param("businessId") Long businessId,
                                                        @Param("phoneNumbers") Collection<String> phoneNumbers,
                                                        @Param("linkTarget") String linkTarget);

    /** Whether this phone number has ever left a low-rating reply to the checkout-review-request
     * automation, for one business — permanently excludes them from the same-day-rebooking
     * win-back nudge (see {@code SameDayRebookingScheduler}). {@code phoneNumber} must already be
     * E.164-normalized. */
    boolean existsByBusinessIdAndPhoneNumberAndNegativeFeedbackAtIsNotNull(Long businessId, String phoneNumber);

    /** Did this number click one of the given tracked links within the window? Used by
     * SameDayRebookingScheduler's early send after a Google/Yelp review-link click. */
    boolean existsByBusinessIdAndPhoneNumberAndLinkTargetInAndClickedAtBetween(
            Long businessId, String phoneNumber, java.util.Collection<String> linkTargets, Instant from, Instant to);

    /** Batch form of "has any OUTBOUND message to this number ever come back with one of these
     * Twilio delivery-status error codes", for one business — same one-query-not-one-per-row
     * pattern as {@link #findPhoneNumbersWithClickedLinkTarget}. */
    @Query("SELECT DISTINCT m.phoneNumber FROM SmsMessage m "
            + "WHERE m.businessId = :businessId AND m.phoneNumber IN :phoneNumbers AND m.deliveryErrorCode IN :errorCodes")
    List<String> findPhoneNumbersWithDeliveryErrorCode(@Param("businessId") Long businessId,
                                                        @Param("phoneNumbers") Collection<String> phoneNumbers,
                                                        @Param("errorCodes") Collection<String> errorCodes);

    /** Most recent time this phone number was sent a click-tracked link to the given target, for
     * one business (any outbound message with that {@code link_target}, sent or not), or
     * {@code null} if never. See {@code SmsMessageLogService#linkEngagement}. */
    @Query("SELECT MAX(m.createdAt) FROM SmsMessage m "
            + "WHERE m.businessId = :businessId AND m.phoneNumber = :phoneNumber "
            + "AND m.linkTarget = :linkTarget AND m.direction = 'OUTBOUND'")
    Instant findLatestLinkSentAt(@Param("businessId") Long businessId, @Param("phoneNumber") String phoneNumber,
                                 @Param("linkTarget") String linkTarget);

    /** Most recent time this phone number actually clicked through a link to the given target, for
     * one business, or {@code null} if never — see {@code SmsMessageLogService#linkEngagement}. */
    @Query("SELECT MAX(m.clickedAt) FROM SmsMessage m "
            + "WHERE m.businessId = :businessId AND m.phoneNumber = :phoneNumber AND m.linkTarget = :linkTarget")
    Instant findLatestLinkClickedAt(@Param("businessId") Long businessId, @Param("phoneNumber") String phoneNumber,
                                    @Param("linkTarget") String linkTarget);

    /** Backs the hub's unread-count badge, for one business — every unread inbound message,
     * regardless of whether it ever matched an automation. */
    long countByBusinessIdAndDirectionAndReadAtIsNull(Long businessId, String direction);

    /** Marks every unread inbound message in one phone number's thread read in a single write, for
     * one business — backs the manager conversation view's "opening a thread marks it read"
     * behavior. Bulk, not a loop of the single-message endpoint. Returns the number of rows it
     * actually touched, so the caller (SmsMessageLogService#markThreadRead) can skip broadcasting
     * an SSE update when there was nothing to mark — see that method's own doc for why this matters. */
    @Modifying
    @Query("UPDATE SmsMessage m SET m.readAt = :now "
            + "WHERE m.businessId = :businessId AND m.phoneNumber = :phoneNumber "
            + "AND m.direction = 'INBOUND' AND m.readAt IS NULL "
            + "AND (m.manualUnreadAt IS NULL OR m.manualUnreadAt < :graceStart)")
    int markThreadRead(@Param("businessId") Long businessId, @Param("phoneNumber") String phoneNumber,
                        @Param("now") Instant now, @Param("graceStart") Instant graceStart);

    /** Marks the short inbound reply(ies) of one review flow read, for the automation that has already answered them
     * (see SmsMessageLogService#markFlowReplyRead). Replies longer than {@code maxLength} are left unread so a person reads them. */
    @Modifying
    @Query("UPDATE SmsMessage m SET m.readAt = :now WHERE m.replyFlowId = :flowId AND m.direction = 'INBOUND' "
            + "AND m.readAt IS NULL AND LENGTH(m.body) <= :maxLength")
    int markFlowRepliesRead(@Param("flowId") Long flowId, @Param("now") Instant now, @Param("maxLength") int maxLength);

    /** "Mark as unread", for one business (see SmsMessageLogService#markThreadUnread) — un-reads
     * only the most recent inbound message in the thread. Native, not JPQL: HQL doesn't support a
     * correlated ORDER BY ... LIMIT 1 subquery, which Postgres does. */
    @Modifying
    @Query(value = "UPDATE sms_message SET read_at = NULL, manual_unread_at = now() WHERE id = ("
            + "  SELECT id FROM sms_message WHERE business_id = :businessId AND phone_number = :phoneNumber"
            + "  AND direction = 'INBOUND' ORDER BY created_at DESC LIMIT 1)", nativeQuery = true)
    void markLastInboundUnread(@Param("businessId") Long businessId, @Param("phoneNumber") String phoneNumber);

    /** 30-day "sent count" shown per automation card, for one business — real sends only, not
     * blocked attempts. */
    long countByBusinessIdAndAutomationKeyAndDirectionAndStatusAndCreatedAtAfter(
            Long businessId, String automationKey, String direction, String status, Instant since);

    /** Same as above, further narrowed to one or more templates — see the original (pre-scoping)
     * doc comment on why this exists (avoids double-counting checkout_review_request's branch
     * reply). Plural because an automation can fire under more than one template key (e.g.
     * checkout_review_request's rating request picks between a with-technician / no-technician
     * variant — see SmsMessageTemplateCatalog). */
    long countByBusinessIdAndAutomationKeyAndTemplateKeyInAndDirectionAndStatusAndCreatedAtAfter(
            Long businessId, String automationKey, java.util.Collection<String> templateKeys, String direction,
            String status, Instant since);

    /** How many of an automation's 30-day sends carried a click-tracked link at all, for one
     * business — the denominator for the automation card's click-through rate. */
    long countByBusinessIdAndAutomationKeyAndDirectionAndStatusAndLinkTargetIsNotNullAndCreatedAtAfter(
            Long businessId, String automationKey, String direction, String status, Instant since);

    /** The numerator for the same click-through rate, for one business — link-carrying sends that
     * were actually clicked. */
    long countByBusinessIdAndAutomationKeyAndDirectionAndStatusAndLinkTargetIsNotNullAndClickedAtIsNotNullAndCreatedAtAfter(
            Long businessId, String automationKey, String direction, String status, Instant since);

    /** 30-day inbound count for an automation, for one business — every inbound message tagged
     * with that automationKey, regardless of what it's actually answering. Correct for an
     * automation that only ever sends one text and expects at most one reply to it (e.g. {@code
     * repeat_customer_winback}); overcounts for {@code checkout_review_request}, where a single
     * rating request can spawn an open-ended back-and-forth (the negative-branch reply invites
     * the customer to keep explaining what happened) that all lands under this same automationKey
     * — see {@link #countByBusinessIdAndAutomationKeyAndDirectionAndReplyFlowIdIsNotNullAndCreatedAtAfter}
     * for the query that automation actually needs. */
    long countByBusinessIdAndAutomationKeyAndDirectionAndCreatedAtAfter(
            Long businessId, String automationKey, String direction, Instant since);

    /** 30-day count of inbound messages that actually answered a pending {@code SmsReplyFlow} —
     * one per flow, since a flow leaves {@code AWAITING_REPLY} (and stops matching new inbound
     * messages) the instant its first reply arrives (see {@code TwilioInboundSmsController}). Used
     * for {@code checkout_review_request}'s reply rate instead of the plain inbound count above:
     * found live 2026-08-21, a reply rate showing 857% ("60/7") — the plain count also swept up
     * every follow-up message in a negative-rating back-and-forth conversation, not just the
     * customer's actual answer to the rating request. */
    long countByBusinessIdAndAutomationKeyAndDirectionAndReplyFlowIdIsNotNullAndCreatedAtAfter(
            Long businessId, String automationKey, String direction, Instant since);

    /** Same as above but excluding a given status — used for {@code checkout_review_request}'s
     * SMS-side reply count specifically, so a rating recorded via the satisfaction email fallback
     * (status {@code RATED_VIA_EMAIL}, see {@code CheckoutReviewRatingController}) isn't
     * double-counted as an SMS reply too. The two channels' counts need to stay genuinely
     * distinct — see {@code SmsAutomationService#list}, and the owner's own request to see SMS
     * and email broken out separately for this automation. */
    long countByBusinessIdAndAutomationKeyAndDirectionAndReplyFlowIdIsNotNullAndStatusNotAndCreatedAtAfter(
            Long businessId, String automationKey, String direction, String excludedStatus, Instant since);

    /** All-time successful-send count of one exact template to one phone number, for one business
     * — used by {@code SmsMessageTemplateService} to deterministically rotate a multi-variant
     * template's wording (count mod variant count) so the same regular customer sees a different
     * body each time instead of an identical one every visit. {@code phoneNumber} must already be
     * E.164-normalized. */
    long countByBusinessIdAndPhoneNumberAndTemplateKeyAndDirectionAndStatus(
            Long businessId, String phoneNumber, String templateKey, String direction, String status);

    /** Newest unread inbound rows first, for one business — the inbox view's default sort. */
    List<SmsMessage> findByBusinessIdAndDirectionAndReadAtIsNullOrderByCreatedAtDesc(Long businessId, String direction);

    // Parameters are explicitly CAST to string — a bare `:phoneNumber` inside CONCAT()/LIKE, when
    // bound null (the common case: no filter applied), leaves Postgres unable to infer its type
    // and it defaults to bytea, which then fails "operator does not exist: text ~~ bytea" against
    // the LIKE operator. The cast fixes the type for both the null-check and the LIKE branch.
    @Query("""
            SELECT m FROM SmsMessage m
            WHERE m.businessId = :businessId
              AND (:phoneNumber IS NULL OR m.phoneNumber LIKE CONCAT('%', CAST(:phoneNumber AS string), '%'))
              AND (:direction IS NULL OR m.direction = CAST(:direction AS string))
              AND (:automationKey IS NULL OR m.automationKey = CAST(:automationKey AS string))
            ORDER BY m.createdAt DESC
            """)
    Page<SmsMessage> search(@Param("businessId") Long businessId,
                             @Param("phoneNumber") String phoneNumber,
                             @Param("direction") String direction,
                             @Param("automationKey") String automationKey,
                             Pageable pageable);

    /** Newest matching message first, across every phone number for one business — backs the
     * manager conversation view's search box for matches buried in a thread's older history. */
    @Query("SELECT m FROM SmsMessage m WHERE m.businessId = :businessId "
            + "AND LOWER(m.body) LIKE LOWER(CONCAT('%', CAST(:q AS string), '%')) "
            + "ORDER BY m.createdAt DESC")
    List<SmsMessage> searchByBodyContaining(@Param("businessId") Long businessId, @Param("q") String q, Pageable pageable);

    /** Phone numbers matching the search box's query by digits or by resolved given-name, for
     * phone numbers the conversation list hasn't necessarily loaded yet — see
     * {@code SmsMessageLogService#searchConversations}'s own doc on why this exists (a business
     * with hundreds of conversations made the old "load every page while searching, then filter
     * client-side" approach freeze the tab, found live 2026-08-27/28). {@code marketing.contacts}
     * is a different service's table (salonLandings), not JPA-mapped here, but lives in the same
     * Postgres database — a native join is safe and simple, no cross-service call needed. A phone
     * number with no {@code marketing.contacts} row at all (resolved only via a live Square lookup
     * — see {@code MarketingContactsService#contactFromLivePhoneLookup}) isn't searchable by name
     * here, only by digits; that's an accepted gap rather than a per-search Square API scan across
     * hundreds of customers. {@code digits} empty skips the phone-number branch entirely (an empty
     * {@code LIKE '%%'} would otherwise match everything). */
    @Query(value = """
            SELECT DISTINCT sm.phone_number
            FROM sms_message sm
            WHERE sm.business_id = :businessId
              AND (
                (:digits <> '' AND sm.phone_number LIKE CONCAT('%', CAST(:digits AS text), '%'))
                OR EXISTS (
                    SELECT 1 FROM marketing.contacts mc
                    WHERE mc.business_id = sm.business_id AND mc.phone_number = sm.phone_number
                      AND mc.given_name IS NOT NULL
                      AND LOWER(mc.given_name) LIKE LOWER(CONCAT('%', CAST(:q AS text), '%'))
                )
              )
            LIMIT 50
            """, nativeQuery = true)
    List<String> findPhoneNumbersMatchingNameOrDigits(@Param("businessId") Long businessId,
                                                        @Param("q") String q, @Param("digits") String digits);

    /** Every reply to the checkout-review-request rating request, for one business — the
     * {@code /owner/reviews} dashboard's full review list (see V120). Not filtered to rows with a
     * {@link SmsMessage#getReplyFlowId()}/{@link SmsMessage#getRating()} set — a reply with
     * neither (no digit in the text, or predating V120's backfill) is still a real review, just
     * one with no attributable provider/rating. */
    List<SmsMessage> findByBusinessIdAndAutomationKeyAndDirectionOrderByCreatedAtDesc(
            Long businessId, String automationKey, String direction);

    /** Rows V120's one-time startup backfill still needs to link back to the flow they replied to
     * (and parse a rating from) — see {@code CheckoutReviewProviderRatingBackfillStartup}. Ordered
     * oldest-first so, when several unlinked messages could plausibly match the same flow (a
     * genuine reply followed by conversational follow-ups), the earliest one is the one the
     * backfill considers for that flow — see that class's own "claim" doc for why. */
    List<SmsMessage> findByBusinessIdAndAutomationKeyAndDirectionAndReplyFlowIdIsNullOrderByCreatedAtAsc(
            Long businessId, String automationKey, String direction);

    /** Candidate outbound sends for {@code WinbackEmailFallbackScheduler}'s evening pass: real
     * sends of either win-back automation, in the given window, that nobody has clicked yet — the
     * scheduler still has to check for an inbound reply separately (an inbound message doesn't
     * imply a click, and isn't itself filterable in this same query without conflating the two
     * directions). {@code automationKeys} plural covers both {@code lapsed_customer_winback} and
     * {@code repeat_customer_winback} in one query. */
    List<SmsMessage> findByBusinessIdAndAutomationKeyInAndDirectionAndStatusAndClickedAtIsNullAndCreatedAtBetween(
            Long businessId, Collection<String> automationKeys, String direction, String status,
            Instant from, Instant to);

    /** Whether this phone number sent any inbound message after the given time, for one business —
     * used by {@code WinbackEmailFallbackScheduler} to skip the email follow-up for anyone who
     * already replied to their SMS, even if they never clicked the link. {@code phoneNumber} must
     * already be E.164-normalized. */
    boolean existsByBusinessIdAndPhoneNumberAndDirectionAndCreatedAtAfter(
            Long businessId, String phoneNumber, String direction, Instant after);

    /** Another automation already texted this number recently (consultation follow-up waits a few
     * days rather than stacking on top of it). Only actually sent messages count. */
    boolean existsByBusinessIdAndPhoneNumberAndDirectionAndStatusAndAutomationKeyNotAndCreatedAtAfter(
            Long businessId, String phoneNumber, String direction, String status, String automationKey, Instant after);

    /** Every {@code reply_flow_id} already in use for this business/automation — the backfill's
     * "claimed" set, so it never links a second message to a flow that already has one (see
     * {@code CheckoutReviewProviderRatingBackfillStartup}). */
    @Query("SELECT DISTINCT m.replyFlowId FROM SmsMessage m WHERE m.businessId = :businessId "
            + "AND m.automationKey = :automationKey AND m.direction = 'INBOUND' AND m.replyFlowId IS NOT NULL")
    List<Long> findDistinctReplyFlowIdsByBusinessIdAndAutomationKey(
            @Param("businessId") Long businessId, @Param("automationKey") String automationKey);
}
