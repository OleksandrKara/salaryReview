package com.salonreview.sms;

import java.util.List;
import java.util.Map;

/**
 * Static, code-level metadata (name + plain-English audience description) per automation key —
 * matches this codebase's "no CMS yet" convention (see {@link SmsTemplateRegistry}). The
 * enabled/disabled *state* itself is DB-backed ({@code sms_automation}, see
 * {@link com.salonreview.domain.SmsAutomation}) so the owner can toggle it; this class only
 * describes what each key means.
 */
public final class SmsAutomationRegistry {

    /** {@code primaryTemplateKeys} disambiguates "how many times did this automation actually
     * fire" from the automation's total outbound row count, for the one automation
     * ({@code checkout_review_request}) that logs more than one distinct template under the same
     * {@code automationKey} — its conditional branch reply (Google review / feedback form) shares
     * the key but isn't itself a new firing of the automation. Two entries here (not one) since
     * the rating request itself picks between a with-technician / no-technician template variant
     * (see {@code SmsMessageTemplateCatalog}) — either counts as one firing. Empty for every other
     * automation, which only ever logs one template per key, so no filtering is needed.
     *
     * <p>{@code SmsAutomationService#list()} also reuses "non-empty" here as the signal for
     * whether the reply count needs to be flow-scoped rather than a plain inbound-message count —
     * the same "more than one template/interaction under one automationKey" property that makes
     * the sent count need filtering is what lets a reply thread balloon past the actual number of
     * rating requests sent (see that query's own doc).
     *
     * <p>{@code tracksClicks}/{@code tracksReplies} say whether a click-through rate / reply rate
     * is even a meaningful thing to show for this automation — see
     * {@code SmsAutomationService#list()}, which only queries those counts when true rather than
     * showing a misleading "0%" for an automation that never links or asks for a reply at all.
     *
     * <p>{@code tracksConversion} says whether this automation's actual business outcome — did the
     * customer come back for a real visit afterward, not just click or reply — can be measured from
     * data we already have: every automation whose whole point is a future visit (both winbacks,
     * both service-lifecycle reminders, same-day rebooking) sets this, since {@code provider_visit}
     * lets us check directly whether a completed visit happened after the send. Unset for
     * automations whose "outcome" isn't a future visit at all — {@code checkout_review_request}'s
     * is a rating, {@code lead_follow_up}/{@code consultation_lead_sms}/{@code four_hand_request}
     * are single confirmations with nothing further to convert into.
     */
    /** SMS is the default/original channel every automation here shipped with; TELEGRAM marks the
     * one exception (see {@code provider_schedule_closure_alert}) that never touches
     * {@code sms_message} at all — it's an internal ops alert to the staff Telegram channel, not a
     * customer-facing text. {@link SmsAutomationService#list} uses this to know its "sent" count
     * lives in a different table (no sms_message row to count) and its click/reply/conversion
     * stats are never meaningful (there's no customer on the other end to click/reply/convert). */
    public enum Channel { SMS, TELEGRAM }

    public record AutomationMeta(String key, String name, String audienceDescription,
                                  List<String> primaryTemplateKeys, boolean tracksClicks, boolean tracksReplies,
                                  boolean tracksConversion, Channel channel) {

        /** Every automation below except {@code provider_schedule_closure_alert} is SMS-channel —
         * this factory keeps their own constructor calls unchanged rather than adding an explicit
         * {@code Channel.SMS} argument to all nine of them. */
        static AutomationMeta sms(String key, String name, String audienceDescription,
                                           List<String> primaryTemplateKeys, boolean tracksClicks,
                                           boolean tracksReplies, boolean tracksConversion) {
            return new AutomationMeta(key, name, audienceDescription, primaryTemplateKeys,
                    tracksClicks, tracksReplies, tracksConversion, Channel.SMS);
        }
    }

    private static final Map<String, AutomationMeta> META = Map.ofEntries(
            Map.entry("closed_today_autoreply", AutomationMeta.sms(
                    "closed_today_autoreply",
                    "Closed today: reply to every incoming text",
                    "Anyone who texts us on the closed day (January 1, 2027) gets one short reply saying we are "
                            + "closed and back online from 8 AM the next morning. One reply per number, never a second "
                            + "or third, never to a blocked or opted-out number. It stops by itself at 8 AM Pacific on "
                            + "January 2, 2027, and can be switched off here at any time.",
                    List.of("closed_today_autoreply"), false, true, false
            )),
            Map.entry("first_contact_autoreply", AutomationMeta.sms(
                    "first_contact_autoreply",
                    "Instant reply to the stock website text",
                    "Someone taps a Text button on a site and sends the prefilled \"Hi! I have a question about "
                            + "...\" without changing it, and we have never texted that number before. An instant "
                            + "reply asks which service they want and when, so the first human answer can already "
                            + "be about booking. Anyone who edited the text or adds a question gets no automatic "
                            + "reply, only the usual staff alert. One reply per number, never to a blocked number. "
                            + "Wording is editable per text (Nails, Nails course, PMU, Academy).",
                    List.of("first_contact_autoreply_nails", "first_contact_autoreply_nails_course", "first_contact_autoreply_pmu",
                            "first_contact_autoreply_academy"), false, true, false
            )),
            Map.entry("four_hand_request", AutomationMeta.sms(
                    "four_hand_request",
                    "4-Hand request confirmation",
                    "Every customer who submits a 4-Hand manicure/pedicure request on mani or akluxnails-home",
                    List.of(), false, false, false
            )),
            Map.entry("academy_lead_funnel", AutomationMeta.sms(
                    "academy_lead_funnel",
                    "PMU Academy request follow-up",
                    "Everyone who requests a course on pmu-annakara.com/academy: right away an email with "
                            + "the course(s), prices and payment plans plus a text asking when to call with "
                            + "our admissions advisor; then emails on day 1 (student reviews), day 3 (any "
                            + "questions?) and day 7 (secure your spot). Stops when the person texts back or "
                            + "staff tap \"Stop follow-ups\" in Telegram (see AcademyLeadFunnelScheduler).",
                    // replied = leads who texted back, "converted" = leads staff marked as talked to
                    // (AcademyLeadFunnelStats), both over leads that got the text.
                    List.of("academy_request_confirmation"), false, true, true
            )),
            Map.entry("consultation_lead_sms", AutomationMeta.sms(
                    "consultation_lead_sms",
                    "Consultation booking confirmation",
                    "Every customer who books a PMU consultation — Square's own confirmation text doesn't "
                            + "reliably fire for this booking type, so a custom one is sent instead. Also "
                            + "pings staff on Telegram (2026-09-25) so a booking doesn't go unnoticed — see "
                            + "TelegramNotificationService#sendConsultationRequestAlert.",
                    List.of(), false, false, false
            )),
            Map.entry("checkout_review_request", AutomationMeta.sms(
                    "checkout_review_request",
                    "Post-checkout satisfaction request",
                    "Every customer who completes an in-salon checkout at the register — 2 minutes later, "
                            + "asked to rate their visit 1–5. A 5-star reply is routed to a Google review the "
                            + "first time, a Yelp review once Google's already been clicked, then a private "
                            + "feedback form once both have been; a low rating gets a plain reply asking what "
                            + "happened. A customer who never replies by text at all gets a one-tap emoji-rating "
                            + "email 24 hours later (see CheckoutReviewEmailFallbackScheduler) — never a second "
                            + "channel for someone who already answered.",
                    // "checkout_rating_request" (no suffix) is the pre-2026-08-20 template key,
                    // from before the with-technician/no-technician split — still real, recent
                    // history inside any 30-day window until 2026-09-20, after which no row will
                    // carry it anymore and this entry becomes safe to delete. Found live
                    // 2026-08-21: omitting it undercounted "sent" by 117 messages for business 1
                    // alone, which is what actually produced the 857% ("60/7") reply-rate bug —
                    // not just the reply-count overcounting fixed alongside this.
                    List.of("checkout_rating_request", "checkout_rating_request_with_technician",
                            "checkout_rating_request_no_technician"),
                    true, true, false
            )),
            Map.entry("consultation_follow_up", AutomationMeta.sms(
                    "consultation_follow_up",
                    "Consultation follow-up",
                    "PMU clients who had a consultation and haven't booked a procedure: day 2 thank-you SMS, "
                            + "day 5 email (how it works, payment plans), day 21 check-in SMS with real openings, "
                            + "day 45 last-chance $75 OFF for 7 days. Stops when they book, reply or opt out, or "
                            + "when staff tap \"Don't message her\" in Telegram (see ConsultationFollowUpScheduler).",
                    List.of("consultation_follow_up_thanks"), false, true, false
            )),
            Map.entry("lead_follow_up", AutomationMeta.sms(
                    "lead_follow_up",
                    "Lead follow-up nudge",
                    "Every lead who leaves contact info but has no upcoming appointment 2 minutes later — "
                            + "a purely helpful, no-incentive text offering to help find a time. Still unbooked "
                            + "at ~24h gets an email properly introducing the studio; still unbooked at ~72h "
                            + "gets one final plain check-in text (see LeadFollowUpScheduler).",
                    // Restricted to the step 1 template only — lead_follow_up_final_nudge (step 3)
                    // shares this same automationKey, and an unfiltered "any send under this key"
                    // count would conflate a NEW lead's first nudge with an existing one's final
                    // check-in, the exact 857% overcounting bug checkout_review_request's own
                    // primaryTemplateKeys entry already fixed for the same reason.
                    List.of("lead_follow_up_nudge"), false, false, false
            )),
            Map.entry("same_day_rebooking_discount", AutomationMeta.sms(
                    "same_day_rebooking_discount",
                    "Same-day rebooking discount",
                    "Every in-salon checkout, 1 hour later (or 2 minutes after they click the Google/Yelp "
                            + "review link), if they haven't already rebooked. Never after 8:45pm: a late visit "
                            + "gets it at 8:45pm, or 10am the next morning, with the offer extended to that day. "
                            + "Consented customers get the $10-off version (min. $99 order), others a plain "
                            + "rebooking reminder with the same link. Customers who neither click nor reply get "
                            + "a follow-up email at 7pm, or at 10am the next morning if the text went out after "
                            + "7pm — see WinbackEmailFallbackScheduler.",
                    List.of(), true, true, true
            )),
            Map.entry("lapsed_customer_winback", AutomationMeta.sms(
                    "lapsed_customer_winback",
                    "Lapsed customer win-back",
                    "Every customer with exactly one all-time visit, 21–35 days after that visit, if they "
                            + "haven't already rebooked — a one-time nudge naming their technician's own "
                            + "schedule; consented customers see a $5-off coupon (min. $99 order) valid until "
                            + "midnight that day, everyone else gets the same link with no discount language. "
                            + "Customers who neither click nor reply by evening also get a follow-up email — "
                            + "see WinbackEmailFallbackScheduler.",
                    List.of(), true, true, true
            )),
            Map.entry("touchup_reminder", AutomationMeta.sms(
                    "touchup_reminder",
                    "Touch-up reminder",
                    "Every customer roughly 4 weeks after a service configured as an \"initial procedure\" "
                            + "(see Service lifecycle settings) — skipped if they've already had or booked a "
                            + "service configured as the matching \"touch-up\". Inert until both roles have at "
                            + "least one service configured for this business.",
                    // tracksConversion, like repeat_customer_winback: did the customer actually
                    // come back for a real visit, not just receive the text — see
                    // ServiceLifecycleReminderSendRepository#countConvertedSince's own doc for why
                    // this checks "any subsequent visit," not specifically a touch-up.
                    List.of(), false, false, true
            )),
            Map.entry("color_booster_reminder", AutomationMeta.sms(
                    "color_booster_reminder",
                    "Annual color booster reminder",
                    "Every customer roughly 12+ months past their most recent \"initial procedure\" or "
                            + "\"color booster\" (see Service lifecycle settings) — skipped if they've already "
                            + "booked a color booster. Recurs roughly annually for a customer who never books. "
                            + "Inert until both roles have at least one service configured for this business.",
                    List.of(), false, false, true
            )),
            Map.entry("repeat_customer_winback", AutomationMeta.sms(
                    "repeat_customer_winback",
                    "Repeat customer win-back",
                    "Every customer with 2+ all-time visits, 40+ days after their last visit, if they haven't "
                            + "already rebooked — a plain, no-discount check-in with a booking link; if their "
                            + "technician changed at their last visit, the text offers to check with their "
                            + "earlier technician by name instead. Repeats every time a customer re-lapses, "
                            + "subject to a 60-day cooldown per customer. Customers who neither click nor reply "
                            + "by evening also get a follow-up email — see WinbackEmailFallbackScheduler.",
                    List.of(), true, true, true
            )),
            // Business 1 only (INTAKE_FORM_BUSINESSES). One text with the intake-form link soon after a
            // first-time client books, one reminder about a day before if still unsigned.
            Map.entry("first_visit_intake_form", AutomationMeta.sms(
                    "first_visit_intake_form",
                    "First-visit intake form",
                    "Every first-time client who books: one text with a short health and preferences form "
                            + "to sign on their phone, and one reminder about a day before if it is still unsigned. "
                            + "Staff see the status and the answers in the CRM, and a short block with the answers "
                            + "(health data, flagged when something needs attention) is written at the top of the "
                            + "Square customer note so technicians see it where they work.",
                    List.of("intake_form_request_with_technician", "intake_form_request_no_technician"),
                    false, false, false
            )),
            // Email-only (owner request 2026-09-05) — no SMS leg at all, so sentLast30Days always
            // reads 0 here (a real, accurate count — zero texts sent under this key — just not
            // where the meaningful "email sent" number lives; see PreVisitNurtureScheduler, which
            // logs its own state on pre_visit_nurture_send rather than sms_message/winback_email_send).
            Map.entry("pre_visit_nurture", AutomationMeta.sms(
                    "pre_visit_nurture",
                    "Pre-visit nurture emails",
                    "Every customer with a confirmed booking — a warm welcome email shortly after "
                            + "booking, then (if the appointment is far enough out) a day-before reminder. "
                            + "Goal is fewer cancellations/no-shows through familiarity with the studio before "
                            + "the visit, not a booking-conversion ask.",
                    List.of(), false, false, false
            )),
            // Telegram-channel, business-1-only (owner request 2026-09-02) — an internal ops alert to
            // the staff Telegram chat, never a customer-facing message, so it tracks no clicks/replies/
            // conversion and has no sms_message rows; see ProviderScheduleClosureAlertScheduler and
            // ProviderScheduleClosureAlertRepository's confirmed-delivery count for its "sent" count.
            Map.entry("provider_schedule_closure_alert", new AutomationMeta(
                    "provider_schedule_closure_alert",
                    "Provider availability-change alert",
                    "Internal alert for a large continuous loss of previously available online booking starts, "
                            + "within the configured notice threshold and confirmed after at least 20 minutes. "
                            + "Booking cutoffs and customer appointments are excluded. At most one Telegram "
                            + "message per provider and affected date. Starts in observation mode; calendar "
                            + "changes are recorded without claiming who changed the schedule.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("pmu_booking_staff_alert", new AutomationMeta(
                    "pmu_booking_staff_alert",
                    "PMU new procedure booking alert",
                    "Heads-up in the PMU team Telegram chat when a client books a procedure on the website "
                            + "(Square source API). Bookings made by staff in the Square dashboard or Square's own "
                            + "booking page are ignored. Consultations have their own team alert.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            // Safety net, always on (no switch): see IntakeCriticalAlertService.
            Map.entry("intake_critical_alert", new AutomationMeta(
                    "intake_critical_alert",
                    "Critical intake answers alert",
                    "When a client signs the intake form with a flagged answer (fungal or contagious "
                            + "condition, cuts or irritated skin, epilepsy: critical; allergies, sensitivity: "
                            + "attention), the team Telegram chat gets an alert with the client, the "
                            + "appointment and the answer. The same warning is written at the top of the Square "
                            + "client note and into the seller note of her upcoming appointments, so the "
                            + "technician sees it on the calendar. Nothing is sent to the client. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("lead_daily_digest", new AutomationMeta(
                    "lead_daily_digest",
                    "Shift start and end digests",
                    "Telegram messages at the start (8:05am PT) and end (7:50pm PT) of the day, split by direction: "
                            + "nails, PMU services and Academy are separate messages. Start: leads to process "
                            + "(overdue callbacks, new leads, PMU: stuck after consultation) and the oldest few. End: "
                            + "what the team handled, who worked and what is left. The Academy message is "
                            + "self-contained so it can be forwarded, and says so when there was nothing to do. "
                            + "Nothing is sent on a quiet nails or PMU day, and each message is sent once.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("lead_reminder_digest", new AutomationMeta(
                    "lead_reminder_digest",
                    "Lead callback reminders digest",
                    "Telegram digest of lead callbacks whose time has come, as separate messages for nails, PMU services and Academy, each with the lead names, masked phones and links. Sent every time reminders fall due; a failed send is retried. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("needs_reply_alert", new AutomationMeta(
                    "needs_reply_alert",
                    "Waiting-for-reply alerts",
                    "Telegram alerts when a client's text waits for an answer during a shift: after 15 minutes to the team chat, after 30 minutes to the owner, plus one message when a shift starts about chats that were already waiting (Academy chats as their own message). Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("inbound_sms_alert", new AutomationMeta(
                    "inbound_sms_alert",
                    "Inbound text alert",
                    "Every text a client sends to the business number is forwarded to the team Telegram chat with the client name and a link to the chat. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("academy_lead_alert", new AutomationMeta(
                    "academy_lead_alert",
                    "Academy new request alert",
                    "Telegram alert in the staff chat for every new Academy course request or newsletter signup, with the lead card link and a button to stop the automatic follow-ups. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("booking_health_alert", new AutomationMeta(
                    "booking_health_alert",
                    "Online booking health alert",
                    "Telegram alert when online booking stops working (a service renamed, deleted or an artist schedule changed) and another when it works again. Checked every few minutes. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("payment_failed_alert", new AutomationMeta(
                    "payment_failed_alert",
                    "Payment failed alert",
                    "Telegram alert in the team chat when a client's website payment fails, with the client and the reason. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("card_on_file_alert", new AutomationMeta(
                    "card_on_file_alert",
                    "Card on file alert",
                    "Telegram alert when a client saves a card on file for a booking. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("same_day_booking_alert", new AutomationMeta(
                    "same_day_booking_alert",
                    "Same-day booking alert",
                    "Telegram heads-up when a client books an appointment for today with short notice, so the technician is ready. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("rebooking_promo_alert", new AutomationMeta(
                    "rebooking_promo_alert",
                    "Same-day rebooking discount booked alert",
                    "Telegram alert when a client uses the same-day rebooking discount. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            )),
            Map.entry("consultation_followup_alert", new AutomationMeta(
                    "consultation_followup_alert",
                    "Consultation follow-up alert",
                    "Telegram alert in the PMU team chat when a consultation follow-up is due, with a link to stop it. Always on.",
                    List.of(), false, false, false, Channel.TELEGRAM
            ))
    );

    /** Safety automations with no switch: reported as on, and turning them off is not offered. */
    public static final java.util.Set<String> ALWAYS_ON = java.util.Set.of("intake_critical_alert", "lead_reminder_digest",
            "needs_reply_alert", "inbound_sms_alert", "academy_lead_alert", "booking_health_alert", "payment_failed_alert",
            "card_on_file_alert", "same_day_booking_alert", "rebooking_promo_alert", "consultation_followup_alert");

    /** Telegram automations whose numbers come from telegram_automation_log (one line per message kind and direction). */
    public static final java.util.Set<String> LOGGED = java.util.Set.of("lead_daily_digest", "lead_reminder_digest", "needs_reply_alert",
            "inbound_sms_alert", "academy_lead_alert", "booking_health_alert", "payment_failed_alert", "card_on_file_alert",
            "same_day_booking_alert", "rebooking_promo_alert", "consultation_followup_alert");

    private SmsAutomationRegistry() {
    }

    /** {@code null} if the key isn't a real automation (e.g. a one-off diagnostic template). */
    public static AutomationMeta describe(String automationKey) {
        return META.get(automationKey);
    }

    public static Map<String, AutomationMeta> all() {
        return META;
    }
}
