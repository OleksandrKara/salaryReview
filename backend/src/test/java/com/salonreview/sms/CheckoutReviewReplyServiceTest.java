package com.salonreview.sms;

import com.salonreview.domain.Business;
import com.salonreview.domain.SmsMessage;
import com.salonreview.domain.SmsReplyFlow;
import com.salonreview.domain.TwilioSmsConfig;
import com.salonreview.repo.BusinessRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.TaskScheduler;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * The reserve-then-finalize two-phase send for the checkout-review-request automation's branch
 * replies — see openspec/changes/sms-automations-hub design.md D4/D6. Each body must contain a
 * short link keyed by a fresh opaque click token (not the row's own id — see design.md D6).
 */
class CheckoutReviewReplyServiceTest {

    private static final String PHONE = "+15551234567";
    private static final String PUBLIC_BASE_URL = "https://salon.akluxnails.com";
    private static final Long BUSINESS_ID = 1L;

    private SmsMessageLogService messageLogService;
    private TwilioSmsConfigService configService;
    private TwilioSmsClient client;
    private TaskScheduler taskScheduler;
    private CheckoutReviewReplyService service;
    private BusinessRepository businessRepository;

    private static TwilioSmsConfig configured() {
        return TwilioSmsConfig.builder()
                .accountSid("AC123").apiKey("SK123").apiSecret("secret").fromPhoneNumber("+15559999999").build();
    }

    private static SmsReplyFlow flow() {
        return SmsReplyFlow.builder().id(1L).businessId(BUSINESS_ID).automationKey("checkout_review_request")
                .phoneNumber(PHONE).state(SmsReplyFlow.STATE_AWAITING_REPLY).build();
    }

    @BeforeEach
    void setUp() {
        messageLogService = mock(SmsMessageLogService.class);
        configService = mock(TwilioSmsConfigService.class);
        client = mock(TwilioSmsClient.class);
        taskScheduler = mock(TaskScheduler.class);
        // Real instance, mocked override repo (no overrides) — exercises the actual
        // SmsMessageTemplateCatalog default wording, same as production with no owner customization.
        var overrideRepo = mock(com.salonreview.repo.SmsTemplateOverrideRepository.class);
        when(overrideRepo.findByBusinessIdAndTemplateKeyAndVariantIndex(any(), any(), anyInt())).thenReturn(java.util.Optional.empty());
        SmsMessageTemplateService templateService = new SmsMessageTemplateService(overrideRepo, mock(com.salonreview.repo.SmsMessageRepository.class));
        businessRepository = mock(BusinessRepository.class);
        when(businessRepository.findById(BUSINESS_ID)).thenReturn(java.util.Optional.of(
                Business.builder().id(BUSINESS_ID).name("AK.LUX.NAILS").build()));
        service = new CheckoutReviewReplyService(messageLogService, configService, client, templateService,
                PUBLIC_BASE_URL, taskScheduler, businessRepository);

        when(messageLogService.generateUniqueClickToken()).thenReturn("abc12");
        when(messageLogService.logOutboundWithLink(eq(BUSINESS_ID), anyString(), eq("checkout_review_request"), eq(PHONE),
                eq(""), eq(false), eq("pending"), eq(null), anyString(), anyString()))
                .thenAnswer(inv -> SmsMessage.builder().id(1L).businessId(BUSINESS_ID).direction("OUTBOUND")
                        .automationKey("checkout_review_request").phoneNumber(PHONE)
                        .templateKey(inv.getArgument(1)).body("").status("NOT_SENT").reason("pending")
                        .linkTarget(inv.getArgument(8)).clickToken(inv.getArgument(9)).build());
    }

    /** The actual Twilio send is deliberately delayed by {@link CheckoutReviewReplyService#REPLY_DELAY}
     * (see that field's own doc) — captures the scheduled task and fires it immediately, so the
     * rest of each test can assert on the send outcome without a real wait. */
    private void sendBranchReplyAndFireDelayedTask(SmsReplyFlow flow, boolean positive) {
        service.sendBranchReply(flow, positive);
        ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
        ArgumentCaptor<Instant> whenCaptor = ArgumentCaptor.forClass(Instant.class);
        verify(taskScheduler).schedule(taskCaptor.capture(), whenCaptor.capture());
        assertThat(whenCaptor.getValue()).isAfterOrEqualTo(Instant.now().plus(CheckoutReviewReplyService.REPLY_DELAY).minusSeconds(1));
        taskCaptor.getValue().run();
    }

    @Test
    @DisplayName("positive branch: reserves a row, body contains a self-referencing /r/{token} short link to the Google review target, sends via Twilio")
    void positiveBranchSendsGoogleReviewLink() throws Exception {
        when(configService.get(BUSINESS_ID)).thenReturn(configured());
        when(client.send(any(), eq(PHONE), anyString())).thenReturn("SM_SID_1");

        sendBranchReplyAndFireDelayedTask(flow(), true);

        var tokenCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageLogService).logOutboundWithLink(eq(BUSINESS_ID), eq("checkout_review_positive_detail"), eq("checkout_review_request"),
                eq(PHONE), eq(""), eq(false), eq("pending"), eq(null), eq(CheckoutReviewLinks.GOOGLE_REVIEW_TARGET),
                tokenCaptor.capture());
        String token = tokenCaptor.getValue();
        assertThat(token).isEqualTo("abc12");

        var bodyCaptor = ArgumentCaptor.forClass(String.class);
        verify(client).send(any(), eq(PHONE), bodyCaptor.capture());
        assertThat(bodyCaptor.getValue()).contains(PUBLIC_BASE_URL + "/r/" + token).doesNotContain("—");

        var savedCaptor = ArgumentCaptor.forClass(SmsMessage.class);
        verify(messageLogService).save(savedCaptor.capture());
        SmsMessage saved = savedCaptor.getValue();
        assertThat(saved.getStatus()).isEqualTo("SENT");
        assertThat(saved.getTwilioMessageSid()).isEqualTo("SM_SID_1");
        assertThat(saved.getBody()).contains(PUBLIC_BASE_URL + "/r/" + token);
    }

    @Test
    @DisplayName("positive branch, already clicked Google but not Yelp: sends the Yelp review link, not Google again")
    void secondPositiveReplyGetsYelpLink() throws Exception {
        when(configService.get(BUSINESS_ID)).thenReturn(configured());
        when(client.send(any(), eq(PHONE), anyString())).thenReturn("SM_SID_3");
        when(messageLogService.hasClickedLinkTarget(BUSINESS_ID, PHONE, CheckoutReviewLinks.GOOGLE_REVIEW_TARGET)).thenReturn(true);

        sendBranchReplyAndFireDelayedTask(flow(), true);

        var tokenCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageLogService).logOutboundWithLink(eq(BUSINESS_ID), eq("checkout_review_positive_yelp"), eq("checkout_review_request"),
                eq(PHONE), eq(""), eq(false), eq("pending"), eq(null), eq(CheckoutReviewLinks.YELP_REVIEW_TARGET),
                tokenCaptor.capture());

        var bodyCaptor = ArgumentCaptor.forClass(String.class);
        verify(client).send(any(), eq(PHONE), bodyCaptor.capture());
        assertThat(bodyCaptor.getValue()).contains(PUBLIC_BASE_URL + "/r/" + tokenCaptor.getValue());
        assertThat(bodyCaptor.getValue()).doesNotContain("—");
    }

    @Test
    @DisplayName("positive branch, already clicked both Google and Yelp: sends the feedback-form link with different copy, not another public review ask")
    void repeatReviewerGetsFeedbackFormInstead() throws Exception {
        when(configService.get(BUSINESS_ID)).thenReturn(configured());
        when(client.send(any(), eq(PHONE), anyString())).thenReturn("SM_SID_4");
        when(messageLogService.hasClickedLinkTarget(BUSINESS_ID, PHONE, CheckoutReviewLinks.GOOGLE_REVIEW_TARGET)).thenReturn(true);
        when(messageLogService.hasClickedLinkTarget(BUSINESS_ID, PHONE, CheckoutReviewLinks.YELP_REVIEW_TARGET)).thenReturn(true);

        sendBranchReplyAndFireDelayedTask(flow(), true);

        var tokenCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageLogService).logOutboundWithLink(eq(BUSINESS_ID), eq("checkout_review_positive_repeat"), eq("checkout_review_request"),
                eq(PHONE), eq(""), eq(false), eq("pending"), eq(null), eq(CheckoutReviewLinks.FEEDBACK_FORM_TARGET),
                tokenCaptor.capture());

        var bodyCaptor = ArgumentCaptor.forClass(String.class);
        verify(client).send(any(), eq(PHONE), bodyCaptor.capture());
        assertThat(bodyCaptor.getValue()).contains(PUBLIC_BASE_URL + "/r/" + tokenCaptor.getValue());
        assertThat(bodyCaptor.getValue()).doesNotContain("share your experience").doesNotContain("—");
    }

    @Test
    @DisplayName("clickedYelp is only checked once Google's already been clicked — an unclicked Google with a stray clicked-Yelp record still gets the Google link")
    void yelpNeverCheckedIfGoogleNotClickedYet() throws Exception {
        when(configService.get(BUSINESS_ID)).thenReturn(configured());
        when(client.send(any(), eq(PHONE), anyString())).thenReturn("SM_SID_5");

        sendBranchReplyAndFireDelayedTask(flow(), true);

        verify(messageLogService, never()).hasClickedLinkTarget(BUSINESS_ID, PHONE, CheckoutReviewLinks.YELP_REVIEW_TARGET);
        verify(messageLogService).logOutboundWithLink(eq(BUSINESS_ID), eq("checkout_review_positive_detail"), eq("checkout_review_request"),
                eq(PHONE), eq(""), eq(false), eq("pending"), eq(null), eq(CheckoutReviewLinks.GOOGLE_REVIEW_TARGET), anyString());
    }

    private void googlePaused(java.time.LocalDate until) {
        when(businessRepository.findById(BUSINESS_ID)).thenReturn(java.util.Optional.of(
                Business.builder().id(BUSINESS_ID).name("AK.LUX.NAILS").reviewYelpFirstUntil(until).build()));
    }

    @Test
    @DisplayName("Google reviews paused: the first ask is a Yelp review, and it never mentions Google")
    void pausedGoogleSendsYelpFirst() throws Exception {
        googlePaused(java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")).plusDays(10));
        when(configService.get(BUSINESS_ID)).thenReturn(configured());
        when(client.send(any(), eq(PHONE), anyString())).thenReturn("SM_SID_P1");

        sendBranchReplyAndFireDelayedTask(flow(), true);

        verify(messageLogService).logOutboundWithLink(eq(BUSINESS_ID), eq(CheckoutReviewReplyService.yelpAskTemplateKey(PHONE)),
                eq("checkout_review_request"), eq(PHONE), eq(""), eq(false), eq("pending"), eq(null),
                eq(CheckoutReviewLinks.YELP_REVIEW_TARGET), anyString());
        var body = ArgumentCaptor.forClass(String.class);
        verify(client).send(any(), eq(PHONE), body.capture());
        assertThat(body.getValue()).contains("Yelp").doesNotContain("Google").doesNotContain("—");
        verify(messageLogService, never()).hasClickedLinkTarget(BUSINESS_ID, PHONE, CheckoutReviewLinks.GOOGLE_REVIEW_TARGET);
    }

    @Test
    @DisplayName("Google reviews paused, Yelp already clicked: the feedback form instead, with copy that mentions only Yelp")
    void pausedGoogleAfterYelpClickedGetsFeedbackForm() throws Exception {
        googlePaused(java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")).plusDays(10));
        when(configService.get(BUSINESS_ID)).thenReturn(configured());
        when(client.send(any(), eq(PHONE), anyString())).thenReturn("SM_SID_P2");
        when(messageLogService.hasClickedLinkTarget(BUSINESS_ID, PHONE, CheckoutReviewLinks.YELP_REVIEW_TARGET)).thenReturn(true);

        sendBranchReplyAndFireDelayedTask(flow(), true);

        verify(messageLogService).logOutboundWithLink(eq(BUSINESS_ID), eq("checkout_review_positive_yelpdone"),
                eq("checkout_review_request"), eq(PHONE), eq(""), eq(false), eq("pending"), eq(null),
                eq(CheckoutReviewLinks.FEEDBACK_FORM_TARGET), anyString());
        var body = ArgumentCaptor.forClass(String.class);
        verify(client).send(any(), eq(PHONE), body.capture());
        assertThat(body.getValue()).contains("Yelp").doesNotContain("Google").doesNotContain("—");
    }

    @Test
    @DisplayName("the pause ends by itself: on the end date the normal Google ask is back")
    void pauseEndsOnItsDate() throws Exception {
        googlePaused(java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")));
        when(configService.get(BUSINESS_ID)).thenReturn(configured());
        when(client.send(any(), eq(PHONE), anyString())).thenReturn("SM_SID_P3");

        sendBranchReplyAndFireDelayedTask(flow(), true);

        verify(messageLogService).logOutboundWithLink(eq(BUSINESS_ID), eq("checkout_review_positive_detail"), eq("checkout_review_request"),
                eq(PHONE), eq(""), eq(false), eq("pending"), eq(null), eq(CheckoutReviewLinks.GOOGLE_REVIEW_TARGET), anyString());
    }

    @Test
    @DisplayName("negative branch: no link — reserves a plain row and asks the customer to reply with what happened")
    void negativeBranchAsksForTextInsteadOfLink() throws Exception {
        when(configService.get(BUSINESS_ID)).thenReturn(configured());
        when(client.send(any(), eq(PHONE), anyString())).thenReturn("SM_SID_2");
        when(messageLogService.logOutbound(eq(BUSINESS_ID), eq("checkout_review_negative"), eq("checkout_review_request"),
                eq(PHONE), eq(""), eq(false), eq("pending"), eq(null)))
                .thenReturn(SmsMessage.builder().id(2L).businessId(BUSINESS_ID).direction("OUTBOUND")
                        .automationKey("checkout_review_request").phoneNumber(PHONE)
                        .templateKey("checkout_review_negative").body("").status("NOT_SENT").reason("pending").build());

        sendBranchReplyAndFireDelayedTask(flow(), false);

        verify(messageLogService).logOutbound(eq(BUSINESS_ID), eq("checkout_review_negative"), eq("checkout_review_request"),
                eq(PHONE), eq(""), eq(false), eq("pending"), eq(null));
        verify(messageLogService, never()).logOutboundWithLink(eq(BUSINESS_ID), eq("checkout_review_negative"), any(), any(), any(), anyBoolean(), any(), any(), any(), any());

        var bodyCaptor = ArgumentCaptor.forClass(String.class);
        verify(client).send(any(), eq(PHONE), bodyCaptor.capture());
        assertThat(bodyCaptor.getValue()).doesNotContain(PUBLIC_BASE_URL).doesNotContain("{{link}}").doesNotContain("—")
                .contains("reply");
    }

    @Test
    @DisplayName("Twilio not configured → reserved row finalized as NOT_SENT with reason, never calls the client")
    void notConfiguredSkipsSend() throws Exception {
        when(configService.get(BUSINESS_ID)).thenReturn(TwilioSmsConfig.builder().build());

        sendBranchReplyAndFireDelayedTask(flow(), true);

        verifyNoInteractions(client);
        var savedCaptor = ArgumentCaptor.forClass(SmsMessage.class);
        verify(messageLogService).save(savedCaptor.capture());
        assertThat(savedCaptor.getValue().getStatus()).isEqualTo("NOT_SENT");
        assertThat(savedCaptor.getValue().getReason()).isEqualTo("not_configured");
    }

    @Test
    @DisplayName("Twilio client throws → reserved row finalized as NOT_SENT/send_failed, exception doesn't propagate")
    void sendFailureIsCaughtAndLogged() throws Exception {
        when(configService.get(BUSINESS_ID)).thenReturn(configured());
        doThrow(new java.io.IOException("boom")).when(client).send(any(), any(), any());

        sendBranchReplyAndFireDelayedTask(flow(), true);

        verify(messageLogService).recordSendFailure(any(SmsMessage.class), any(java.io.IOException.class));
    }

    @Test
    @DisplayName("sendBranchReply returns before the Twilio send happens — the send only fires once the scheduled task runs")
    void sendDoesNotHappenSynchronously() throws Exception {
        when(configService.get(BUSINESS_ID)).thenReturn(configured());

        service.sendBranchReply(flow(), true);

        verifyNoInteractions(client);
        verify(messageLogService, never()).save(any());
    }

    @Test
    void googleAskSplitsPhonesIntoTwoStableArms() {
        // PHONE lands in the "mention the service" arm, the next number in the control arm; the
        // same phone always gets the same arm.
        assertThat(CheckoutReviewReplyService.googleAskTemplateKey(PHONE)).isEqualTo("checkout_review_positive_detail");
        assertThat(CheckoutReviewReplyService.googleAskTemplateKey("+15551234568")).isEqualTo("checkout_review_positive");
        assertThat(CheckoutReviewReplyService.googleAskTemplateKey(PHONE))
                .isEqualTo(CheckoutReviewReplyService.googleAskTemplateKey(PHONE));
        long detail = java.util.stream.IntStream.range(0, 1000)
                .mapToObj(i -> "+1619555" + String.format("%04d", i))
                .filter(p -> CheckoutReviewReplyService.googleAskTemplateKey(p).endsWith("_detail")).count();
        assertThat(detail).isBetween(400L, 600L);
    }
}
