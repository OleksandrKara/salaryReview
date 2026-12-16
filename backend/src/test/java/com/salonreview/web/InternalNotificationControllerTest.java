package com.salonreview.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.config.InternalApiProperties;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.repo.SameDayRebookingGroupMembershipRepository;
import com.salonreview.sms.PromoConfigService;
import com.salonreview.sms.RebookingPromoSigner;
import com.salonreview.sms.TwilioSmsService;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import com.salonreview.telegram.TelegramNotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Standalone {@code MockMvc} — unlike every other controller in this app, auth here is the
 * controller's own {@code X-Internal-Api-Key} check (there's no session for service-to-service
 * callers), so it's tested directly rather than left to {@code SecurityConfig}.
 */
class InternalNotificationControllerTest {
    private com.salonreview.sms.VipRebookEligibilityService vipService;
    private com.salonreview.marketing.AcademyLeadService academyLeads;

    private static final String BODY = "{\"source\":\"mani\",\"customerName\":\"Jane\",\"phoneNumber\":\"+15551234567\"," +
            "\"requestedServices\":\"manicure\",\"preferredStartAt\":\"2026-08-01T18:00:00Z\",\"note\":null}";

    private InternalApiProperties props;
    private TelegramNotificationService telegram;
    private TwilioSmsService sms;
    private RebookingPromoSigner promoSigner;
    private PromoConfigService promoConfigService;
    private SameDayRebookingGroupMembershipRepository groupMembershipRepository;
    private SquareClient square;
    private BusinessRepository businessesMock;
    private MockMvc mvc;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        props = mock(InternalApiProperties.class);
        telegram = mock(TelegramNotificationService.class);
        sms = mock(TwilioSmsService.class);
        promoSigner = mock(RebookingPromoSigner.class);
        promoConfigService = mock(PromoConfigService.class);
        when(promoConfigService.get(1L, "REBOOK10"))
                .thenReturn(java.util.Optional.of(new PromoConfigService.PromoTerms(1000, null, "grp1", true)));
        when(promoConfigService.get(1L, "WINBACK5"))
                .thenReturn(java.util.Optional.of(new PromoConfigService.PromoTerms(500, 9900L, "grp2", true)));
        vipService = mock(com.salonreview.sms.VipRebookEligibilityService.class);
        academyLeads = mock(com.salonreview.marketing.AcademyLeadService.class);
        groupMembershipRepository = mock(SameDayRebookingGroupMembershipRepository.class);
        square = mock(SquareClient.class);
        SquareClientProvider squareClientProvider = mock(SquareClientProvider.class);
        businessesMock = mock(BusinessRepository.class);
        when(businessesMock.legacySmsBusiness()).thenReturn(Business.builder().id(1L).name("Test").shortCode("test")
                .timezone("UTC").active(true).build());
        when(businessesMock.findByShortCode("test")).thenReturn(java.util.Optional.of(
                Business.builder().id(1L).name("Test").shortCode("test").timezone("UTC").active(true).build()));
        when(businessesMock.findById(1L)).thenReturn(java.util.Optional.of(
                Business.builder().id(1L).name("Test").shortCode("test").timezone("UTC").active(true).build()));
        when(squareClientProvider.forBusiness(1L)).thenReturn(square);
        InternalNotificationController controller = new InternalNotificationController(
                props, telegram, sms, promoSigner, promoConfigService, groupMembershipRepository,
                squareClientProvider, businessesMock, vipService, academyLeads,
                org.mockito.Mockito.mock(GeoIpService.class), new com.salonreview.sms.PromoAutoDiscountSwitch(true));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("missing key header → 401")
    void missingKeyReturns401() throws Exception {
        when(props.getKey()).thenReturn("secret");

        mvc.perform(post("/api/internal/notifications/four-hand-request")
                        .contentType("application/json").content(BODY))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("wrong key header → 401")
    void wrongKeyReturns401() throws Exception {
        when(props.getKey()).thenReturn("secret");

        mvc.perform(post("/api/internal/notifications/four-hand-request")
                        .header("X-Internal-Api-Key", "wrong")
                        .contentType("application/json").content(BODY))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("blank configured key → every call 401s, even with a matching-looking header")
    void blankConfiguredKeyAlwaysRejects() throws Exception {
        when(props.getKey()).thenReturn("");

        mvc.perform(post("/api/internal/notifications/four-hand-request")
                        .header("X-Internal-Api-Key", "")
                        .contentType("application/json").content(BODY))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("correct key + alert sent → 200 sent:true")
    void correctKeySentTrue() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(telegram.sendFourHandRequestAlert(any(), any())).thenReturn(true);

        mvc.perform(post("/api/internal/notifications/four-hand-request")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(true));

        // BODY carries neither businessShortCode nor businessId — mani/akluxnails-home's real,
        // current callers send neither — so this must resolve to Business A (legacySmsBusiness,
        // stubbed to id 1 above), the same backward-compatible default resolveBusiness already
        // gives every other endpoint in this controller.
        verify(telegram).sendFourHandRequestAlert(eq(1L), any());
    }

    @Test
    @DisplayName("correct key + alert not configured → 200 sent:false, not an error")
    void correctKeySentFalse() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(telegram.sendFourHandRequestAlert(any(), any())).thenReturn(false);

        mvc.perform(post("/api/internal/notifications/four-hand-request")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(false));
    }

    private static final String SMS_BODY = "{\"templateKey\":\"four_hand_request_received\","
            + "\"phoneNumber\":\"+15551234567\",\"variables\":{\"name\":\"Jane\"}}";

    @Test
    @DisplayName("sms/send: missing key → 401")
    void smsSendMissingKeyReturns401() throws Exception {
        when(props.getKey()).thenReturn("secret");

        mvc.perform(post("/api/internal/notifications/sms/send")
                        .contentType("application/json").content(SMS_BODY))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("sms/send: correct key + sent → 200 sent:true, reason:null")
    void smsSendSentTrue() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(sms.sendTemplated(any(), anyString(), anyString(), any())).thenReturn(new TwilioSmsService.SmsSendResult(true, null));

        mvc.perform(post("/api/internal/notifications/sms/send")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(SMS_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(true))
                .andExpect(jsonPath("$.reason").doesNotExist());
    }

    @Test
    @DisplayName("sms/send: correct key + blocked → 200 sent:false with reason, not an error")
    void smsSendBlockedWithReason() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(sms.sendTemplated(any(), anyString(), anyString(), any())).thenReturn(new TwilioSmsService.SmsSendResult(false, "no_consent"));

        mvc.perform(post("/api/internal/notifications/sms/send")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(SMS_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(false))
                .andExpect(jsonPath("$.reason").value("no_consent"));
    }

    @Test
    @DisplayName("sms/send: no businessId/businessShortCode → resolves to legacySmsBusiness (mani's existing caller, unchanged)")
    void smsSendNoBusinessDefaultsToLegacy() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(sms.sendTemplated(any(), anyString(), anyString(), any())).thenReturn(new TwilioSmsService.SmsSendResult(true, null));

        mvc.perform(post("/api/internal/notifications/sms/send")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(SMS_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(true));

        verify(sms).sendTemplated(1L, "four_hand_request_received", "+15551234567", java.util.Map.of("name", "Jane"));
    }

    @Test
    @DisplayName("sms/send: businessId present → sends for that business, not the legacy default")
    void smsSendWithBusinessIdUsesThatBusiness() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(businessesMock.findById(2L)).thenReturn(java.util.Optional.of(
                Business.builder().id(2L).name("PMU").shortCode("pmu").timezone("UTC").active(true).build()));
        when(sms.sendTemplated(org.mockito.ArgumentMatchers.eq(2L), anyString(), anyString(), any()))
                .thenReturn(new TwilioSmsService.SmsSendResult(true, null));
        String pmuBody = "{\"templateKey\":\"consultation_request_confirmation\","
                + "\"phoneNumber\":\"+15551234567\",\"variables\":{\"name\":\"Jane\"},\"businessId\":2}";

        mvc.perform(post("/api/internal/notifications/sms/send")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(pmuBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(true));

        verify(sms).sendTemplated(2L, "consultation_request_confirmation", "+15551234567", java.util.Map.of("name", "Jane"));
    }

    @Test
    @DisplayName("sms/send: unrecognized businessShortCode → sent:false unknown_business, never falls back to legacy business")
    void smsSendUnknownBusinessShortCodeRefused() throws Exception {
        when(props.getKey()).thenReturn("secret");
        String bogusBody = "{\"templateKey\":\"four_hand_request_received\","
                + "\"phoneNumber\":\"+15551234567\",\"variables\":{\"name\":\"Jane\"},\"businessShortCode\":\"nonexistent\"}";

        mvc.perform(post("/api/internal/notifications/sms/send")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(bogusBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(false))
                .andExpect(jsonPath("$.reason").value("unknown_business"));

        org.mockito.Mockito.verifyNoInteractions(sms);
    }

    private static final String ENROLL_BODY = "{\"squareCustomerId\":\"cust1\",\"expEpochSeconds\":9999999999,\"signature\":\"sig123\"}";

    @Test
    @DisplayName("rebooking-promo/enroll: missing key → 401")
    void enrollMissingKeyReturns401() throws Exception {
        when(props.getKey()).thenReturn("secret");

        mvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .contentType("application/json").content(ENROLL_BODY))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("rebooking-promo/enroll: invalid signature → 200 enrolled:false, no Square call")
    void enrollInvalidSignatureNotEnrolled() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(false);

        mvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(ENROLL_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(false))
                .andExpect(jsonPath("$.reason").value("invalid_signature"));

        verifyNoSquareCall();
    }

    @Test
    @DisplayName("rebooking-promo/enroll: valid signature + unexpired → enrolls in Square group, writes membership")
    void enrollValidSignatureEnrolls() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);

        mvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(ENROLL_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(true));

        verify(square).addCustomerToGroup("cust1", "grp1");
        org.mockito.ArgumentCaptor<com.salonreview.domain.SameDayRebookingGroupMembership> captor =
                org.mockito.ArgumentCaptor.forClass(com.salonreview.domain.SameDayRebookingGroupMembership.class);
        verify(groupMembershipRepository).save(captor.capture());
        // Regression guard: the expiry scheduler needs the group a membership row actually
        // enrolled into (see V71) to remove it from the right one later — this was previously
        // never set at all, silently defaulting to null on every row.
        assertThat(captor.getValue().getGroupId()).isEqualTo("grp1");
        verify(telegram).sendRebookingPromoAlert(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("rebooking-promo/enroll: a visit on a later day is not put in the group now; it is enrolled on the visit day")
    void enrollForALaterVisitWaitsForTheVisitDay() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);
        String later = java.time.Instant.now().plus(java.time.Duration.ofDays(10)).toString();
        String body = "{\"squareCustomerId\":\"cust1\",\"expEpochSeconds\":9999999999,\"signature\":\"sig123\","
                + "\"appointmentStartAt\":\"" + later + "\"}";

        mvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(true))
                .andExpect(jsonPath("$.activation").value("visit_day"));

        verify(square, org.mockito.Mockito.never()).addCustomerToGroup(any(), any());
        org.mockito.Mockito.verifyNoInteractions(groupMembershipRepository);
        verify(telegram).sendRebookingPromoAlert(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("rebooking-promo/enroll: with the automatic discount switched off nobody is put in the Square group (manual order-level discount)")
    void enrollWithAutoDiscountOffDoesNotTouchSquare() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);
        com.salonreview.square.SquareClientProvider offProvider = mock(com.salonreview.square.SquareClientProvider.class);
        when(offProvider.forBusiness(1L)).thenReturn(square);
        InternalNotificationController off = new InternalNotificationController(
                props, telegram, sms, promoSigner, promoConfigService, groupMembershipRepository,
                offProvider, businessesMock, vipService, academyLeads,
                org.mockito.Mockito.mock(GeoIpService.class), new com.salonreview.sms.PromoAutoDiscountSwitch(false));
        org.springframework.test.web.servlet.MockMvc offMvc = MockMvcBuilders.standaloneSetup(off).build();

        offMvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(ENROLL_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(true))
                .andExpect(jsonPath("$.activation").value("manual"));

        verify(square, org.mockito.Mockito.never()).addCustomerToGroup(any(), any());
        org.mockito.Mockito.verifyNoInteractions(groupMembershipRepository);
        verify(telegram).sendRebookingPromoAlert(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("rebooking-promo/enroll: valid signature but already-expired exp → not enrolled")
    void enrollExpiredNotEnrolled() throws Exception {
        when(props.getKey()).thenReturn("secret");
        String pastBody = "{\"squareCustomerId\":\"cust1\",\"expEpochSeconds\":1,\"signature\":\"sig123\"}";
        when(promoSigner.verify("REBOOK10", 1L, "sig123")).thenReturn(true);

        mvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(pastBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(false))
                .andExpect(jsonPath("$.reason").value("expired"));

        verifyNoSquareCall();
    }

    private void verifyNoSquareCall() {
        org.mockito.Mockito.verifyNoInteractions(square);
    }

    @Test
    @DisplayName("rebooking-promo/enroll: promoCode WINBACK5 → verifies against WINBACK5, enrolls in the winback group")
    void enrollWinbackPromoCodeUsesWinbackGroup() throws Exception {
        when(props.getKey()).thenReturn("secret");
        String winbackBody = "{\"squareCustomerId\":\"cust1\",\"expEpochSeconds\":9999999999,"
                + "\"signature\":\"sig123\",\"promoCode\":\"WINBACK5\"}";
        when(promoSigner.verify("WINBACK5", 9999999999L, "sig123")).thenReturn(true);

        mvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(winbackBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(true));

        verify(square).addCustomerToGroup("cust1", "grp2");
        org.mockito.ArgumentCaptor<com.salonreview.domain.SameDayRebookingGroupMembership> captor =
                org.mockito.ArgumentCaptor.forClass(com.salonreview.domain.SameDayRebookingGroupMembership.class);
        verify(groupMembershipRepository).save(captor.capture());
        // Regression guard: without this, the expiry scheduler would later try to remove this
        // customer from the $10 group they were never actually added to, leaving them stuck in
        // the real $5 winback group forever (see V71 / SameDayRebookingGroupExpiryScheduler).
        assertThat(captor.getValue().getGroupId()).isEqualTo("grp2");
        verify(promoSigner, org.mockito.Mockito.never())
                .verify(org.mockito.ArgumentMatchers.eq("REBOOK10"), org.mockito.ArgumentMatchers.anyLong(), anyString());
    }

    @Test
    @DisplayName("rebooking-promo/enroll: promoCode omitted → defaults to REBOOK10 (backward compatible)")
    void enrollMissingPromoCodeDefaultsToRebook10() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);

        mvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(ENROLL_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(true));

        verify(square).addCustomerToGroup("cust1", "grp1");
    }

    @Test
    @DisplayName("rebooking-promo/enroll: businessShortCode for another business → resolves and enrolls against that business's own Square account")
    void enrollWithBusinessShortCodeUsesThatBusiness() throws Exception {
        when(props.getKey()).thenReturn("secret");
        SquareClient otherSquare = mock(SquareClient.class);
        SquareClientProvider squareClientProvider = mock(SquareClientProvider.class);
        // rebuild the controller wired to a provider that distinguishes the two businesses
        BusinessRepository businesses = mock(BusinessRepository.class);
        when(businesses.legacySmsBusiness()).thenReturn(Business.builder().id(1L).name("Test").shortCode("test")
                .timezone("UTC").active(true).build());
        when(businesses.findByShortCode("pmu")).thenReturn(java.util.Optional.of(
                Business.builder().id(2L).name("PMU").shortCode("pmu").timezone("UTC").active(true).build()));
        when(squareClientProvider.forBusiness(2L)).thenReturn(otherSquare);
        when(promoConfigService.get(2L, "REBOOK10"))
                .thenReturn(java.util.Optional.of(new PromoConfigService.PromoTerms(1500, null, "pmugrp", true)));
        InternalNotificationController controller = new InternalNotificationController(
                props, telegram, sms, promoSigner, promoConfigService, groupMembershipRepository,
                squareClientProvider, businesses, vipService, academyLeads,
                org.mockito.Mockito.mock(GeoIpService.class), new com.salonreview.sms.PromoAutoDiscountSwitch(true));
        MockMvc pmuMvc = MockMvcBuilders.standaloneSetup(controller).build();
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);
        String pmuBody = "{\"squareCustomerId\":\"cust1\",\"expEpochSeconds\":9999999999,"
                + "\"signature\":\"sig123\",\"businessShortCode\":\"pmu\"}";

        pmuMvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(pmuBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(true));

        verify(otherSquare).addCustomerToGroup("cust1", "pmugrp");
        org.mockito.Mockito.verifyNoInteractions(square);
    }

    @Test
    @DisplayName("rebooking-promo/enroll: businessId (no shortCode) → resolves by numeric id, same as salonLandings's own BusinessContext sends")
    void enrollWithBusinessIdUsesThatBusiness() throws Exception {
        when(props.getKey()).thenReturn("secret");
        SquareClient otherSquare = mock(SquareClient.class);
        SquareClientProvider squareClientProvider = mock(SquareClientProvider.class);
        BusinessRepository businesses = mock(BusinessRepository.class);
        when(businesses.legacySmsBusiness()).thenReturn(Business.builder().id(1L).name("Test").shortCode("test")
                .timezone("UTC").active(true).build());
        when(businesses.findById(2L)).thenReturn(java.util.Optional.of(
                Business.builder().id(2L).name("PMU").shortCode("pmu").timezone("UTC").active(true).build()));
        when(squareClientProvider.forBusiness(2L)).thenReturn(otherSquare);
        when(promoConfigService.get(2L, "REBOOK10"))
                .thenReturn(java.util.Optional.of(new PromoConfigService.PromoTerms(1500, null, "pmugrp", true)));
        InternalNotificationController controller = new InternalNotificationController(
                props, telegram, sms, promoSigner, promoConfigService, groupMembershipRepository,
                squareClientProvider, businesses, vipService, academyLeads,
                org.mockito.Mockito.mock(GeoIpService.class), new com.salonreview.sms.PromoAutoDiscountSwitch(true));
        MockMvc pmuMvc = MockMvcBuilders.standaloneSetup(controller).build();
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);
        String pmuBody = "{\"squareCustomerId\":\"cust1\",\"expEpochSeconds\":9999999999,"
                + "\"signature\":\"sig123\",\"businessId\":2}";

        pmuMvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(pmuBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(true));

        verify(otherSquare).addCustomerToGroup("cust1", "pmugrp");
        verify(businesses, org.mockito.Mockito.never()).findByShortCode(any());
    }

    @Test
    @DisplayName("rebooking-promo/enroll: unrecognized businessShortCode → unknown_business, never falls back to Business A")
    void enrollUnknownBusinessShortCodeIsRefused() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);
        String bogusBody = "{\"squareCustomerId\":\"cust1\",\"expEpochSeconds\":9999999999,"
                + "\"signature\":\"sig123\",\"businessShortCode\":\"nonexistent\"}";

        mvc.perform(post("/api/internal/rebooking-promo/enroll")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(bogusBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(false))
                .andExpect(jsonPath("$.reason").value("unknown_business"));

        verifyNoSquareCall();
    }

    @Test
    @DisplayName("rebooking-promo/verify: valid signature, unexpired, configured business/promo → valid:true with the live discount amount")
    void verifyReturnsConfiguredAmount() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/internal/rebooking-promo/verify")
                        .header("X-Internal-Api-Key", "secret")
                        .param("promoCode", "REBOOK10").param("expEpochSeconds", "9999999999")
                        .param("signature", "sig123").param("businessShortCode", "test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.discountCents").value(1000));
    }

    @Test
    @DisplayName("rebooking-promo/verify: businessId (no shortCode) → resolves by numeric id")
    void verifyWithBusinessIdResolvesByNumericId() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/internal/rebooking-promo/verify")
                        .header("X-Internal-Api-Key", "secret")
                        .param("promoCode", "REBOOK10").param("expEpochSeconds", "9999999999")
                        .param("signature", "sig123").param("businessId", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.discountCents").value(1000));
    }

    @Test
    @DisplayName("rebooking-promo/verify: bad signature → valid:false, never leaks whether the business/promo would've been configured")
    void verifyInvalidSignatureReturnsFalse() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "wrong")).thenReturn(false);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/internal/rebooking-promo/verify")
                        .header("X-Internal-Api-Key", "secret")
                        .param("promoCode", "REBOOK10").param("expEpochSeconds", "9999999999")
                        .param("signature", "wrong").param("businessShortCode", "test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false));
    }

    @Test
    @DisplayName("rebooking-promo/verify: already-expired exp → valid:false even with a real signature")
    void verifyExpiredReturnsFalse() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 1L, "sig123")).thenReturn(true);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/internal/rebooking-promo/verify")
                        .header("X-Internal-Api-Key", "secret")
                        .param("promoCode", "REBOOK10").param("expEpochSeconds", "1")
                        .param("signature", "sig123").param("businessShortCode", "test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false));
    }

    @Test
    @DisplayName("rebooking-promo/verify: valid signature but business has no row for this promo → valid:false")
    void verifyUnconfiguredReturnsFalse() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoSigner.verify("REBOOK10", 9999999999L, "sig123")).thenReturn(true);
        when(promoConfigService.get(1L, "REBOOK10")).thenReturn(java.util.Optional.empty());

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/internal/rebooking-promo/verify")
                        .header("X-Internal-Api-Key", "secret")
                        .param("promoCode", "REBOOK10").param("expEpochSeconds", "9999999999")
                        .param("signature", "sig123").param("businessShortCode", "test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false));
    }

    private static final String CARD_ON_FILE_BODY = "{\"event\":\"DECLINED\",\"customerName\":\"Jane Doe\","
            + "\"phoneNumber\":\"+15551234567\",\"errorCode\":\"CVV_FAILURE\",\"failedAttempts\":2}";

    @Test
    @DisplayName("card-on-file: missing key → 401, nothing sent")
    void cardOnFileMissingKeyReturns401() throws Exception {
        when(props.getKey()).thenReturn("secret");
        mvc.perform(post("/api/internal/notifications/card-on-file")
                        .contentType("application/json").content(CARD_ON_FILE_BODY))
                .andExpect(status().isUnauthorized());
        org.mockito.Mockito.verifyNoInteractions(telegram);
    }

    @Test
    @DisplayName("card-on-file: no business given → legacy business (akluxnails-home), alert sent with event and code")
    void cardOnFileSendsAlertForLegacyBusiness() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(businessesMock.legacySmsBusiness()).thenReturn(
                Business.builder().id(1L).name("AK.LUX.NAILS").shortCode("akl").timezone("UTC").active(true).build());
        when(telegram.sendCardOnFileAlert(org.mockito.ArgumentMatchers.eq(1L), any())).thenReturn(true);

        mvc.perform(post("/api/internal/notifications/card-on-file")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(CARD_ON_FILE_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(true));

        org.mockito.ArgumentCaptor<com.salonreview.telegram.CardOnFileNotification> captor =
                org.mockito.ArgumentCaptor.forClass(com.salonreview.telegram.CardOnFileNotification.class);
        verify(telegram).sendCardOnFileAlert(org.mockito.ArgumentMatchers.eq(1L), captor.capture());
        assertThat(captor.getValue().event()).isEqualTo(com.salonreview.telegram.CardOnFileNotification.Event.DECLINED);
        assertThat(captor.getValue().errorCode()).isEqualTo("CVV_FAILURE");
        assertThat(captor.getValue().failedAttempts()).isEqualTo(2);
    }

    @Test
    @DisplayName("card-on-file: missing event → 400, nothing sent")
    void cardOnFileMissingEventRejected() throws Exception {
        when(props.getKey()).thenReturn("secret");
        mvc.perform(post("/api/internal/notifications/card-on-file")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content("{\"customerName\":\"Jane\"}"))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(telegram);
    }

    private static final String PAYMENT_FAILED_BODY = "{\"customerName\":\"Tara Lumley\",\"phoneNumber\":\"+15551234567\","
            + "\"serviceName\":\"Touch-Up\",\"amount\":100.0,\"errorMessage\":\"Your card was declined.\","
            + "\"errorCode\":\"CARD_DECLINED\",\"clientError\":true,\"businessId\":2}";

    @Test
    @DisplayName("payment-failed: missing key → 401")
    void paymentFailedMissingKeyReturns401() throws Exception {
        when(props.getKey()).thenReturn("secret");

        mvc.perform(post("/api/internal/notifications/payment-failed")
                        .contentType("application/json").content(PAYMENT_FAILED_BODY))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("payment-failed: correct key, businessId present → resolves that business, sends alert")
    void paymentFailedWithBusinessIdSendsAlert() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(businessesMock.findById(2L)).thenReturn(java.util.Optional.of(
                Business.builder().id(2L).name("PMU").shortCode("pmu").timezone("UTC").active(true).build()));
        when(telegram.sendPaymentFailedAlert(org.mockito.ArgumentMatchers.eq(2L), any())).thenReturn(true);

        mvc.perform(post("/api/internal/notifications/payment-failed")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(PAYMENT_FAILED_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(true));

        org.mockito.ArgumentCaptor<com.salonreview.telegram.PaymentFailedNotification> captor =
                org.mockito.ArgumentCaptor.forClass(com.salonreview.telegram.PaymentFailedNotification.class);
        verify(telegram).sendPaymentFailedAlert(org.mockito.ArgumentMatchers.eq(2L), captor.capture());
        assertThat(captor.getValue().customerName()).isEqualTo("Tara Lumley");
        assertThat(captor.getValue().serviceName()).isEqualTo("Touch-Up");
        assertThat(captor.getValue().errorCode()).isEqualTo("CARD_DECLINED");
        assertThat(captor.getValue().clientError()).isTrue();
    }

    @Test
    @DisplayName("payment-failed: unrecognized businessShortCode → sent:false unknown_business, never falls back to legacy business")
    void paymentFailedUnknownBusinessShortCodeRefused() throws Exception {
        when(props.getKey()).thenReturn("secret");
        String bogusBody = "{\"customerName\":\"Tara Lumley\",\"phoneNumber\":\"+15551234567\","
                + "\"serviceName\":\"Touch-Up\",\"amount\":100.0,\"errorMessage\":\"Unable to process payment\","
                + "\"clientError\":false,\"businessShortCode\":\"nonexistent\"}";

        mvc.perform(post("/api/internal/notifications/payment-failed")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(bogusBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(false))
                .andExpect(jsonPath("$.reason").value("unknown_business"));

        org.mockito.Mockito.verifyNoInteractions(telegram);
    }

    // --- VIP rebooking perk (2026-10-01) -----------------------------------------------------------

    @Test
    @DisplayName("enroll VIP10: appointment within 4 weeks → enrolled; later → outside_window, no Square call")
    void enrollVipWindow() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(promoConfigService.get(1L, "VIP10"))
                .thenReturn(java.util.Optional.of(new PromoConfigService.PromoTerms(1000, null, "grp1", true)));
        when(promoSigner.verify("VIP10", 9999999999L, "sig123")).thenReturn(true);
        String inside = java.time.Instant.now().plus(java.time.Duration.ofDays(20)).toString();
        String outside = java.time.Instant.now().plus(java.time.Duration.ofDays(40)).toString();

        mvc.perform(post("/api/internal/rebooking-promo/enroll").header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content("{\"squareCustomerId\":\"cust1\",\"expEpochSeconds\":9999999999,"
                                + "\"signature\":\"sig123\",\"promoCode\":\"VIP10\",\"appointmentStartAt\":\"" + outside + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(false))
                .andExpect(jsonPath("$.reason").value("outside_window"));
        verifyNoSquareCall();

        mvc.perform(post("/api/internal/rebooking-promo/enroll").header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content("{\"squareCustomerId\":\"cust1\",\"expEpochSeconds\":9999999999,"
                                + "\"signature\":\"sig123\",\"promoCode\":\"VIP10\",\"appointmentStartAt\":\"" + inside + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enrolled").value(true))
                .andExpect(jsonPath("$.activation").value("visit_day"));
        // accepted, and put in the group on the day of the visit (PromoVisitDayEnrollmentService)
        verify(square, org.mockito.Mockito.never()).addCustomerToGroup(any(), any());
    }

    @Test
    @DisplayName("vip-rebook/check: missing key → 401; eligible → signed offer + personalization; not eligible → reason only")
    void vipCheck() throws Exception {
        mvc.perform(post("/api/internal/vip-rebook/check").contentType("application/json").content("{\"phoneNumber\":\"6195550100\"}"))
                .andExpect(status().isUnauthorized());

        when(props.getKey()).thenReturn("secret");
        when(vipService.check(1L, "6195550100")).thenReturn(new com.salonreview.sms.VipRebookEligibilityService.Result(
                true, null, "cust1", "Ina", "Lesya", "TM1", false, 1800000000L, "sigVIP", 1802419200L));
        mvc.perform(post("/api/internal/vip-rebook/check").header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content("{\"phoneNumber\":\"6195550100\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(true))
                .andExpect(jsonPath("$.promoCode").value("VIP10"))
                .andExpect(jsonPath("$.signature").value("sigVIP"))
                .andExpect(jsonPath("$.givenName").value("Ina"))
                .andExpect(jsonPath("$.technicianName").value("Lesya"))
                .andExpect(jsonPath("$.newClient").value(false))
                .andExpect(jsonPath("$.squareCustomerId").doesNotExist());

        when(vipService.check(1L, "6195550199")).thenReturn(com.salonreview.sms.VipRebookEligibilityService.Result.no("no_visit_today"));
        mvc.perform(post("/api/internal/vip-rebook/check").header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content("{\"phoneNumber\":\"6195550199\"}"))
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reason").value("no_visit_today"))
                .andExpect(jsonPath("$.signature").doesNotExist());
    }

    @Test
    @DisplayName("academy/leads: saves the request for the given business and reports the legs")
    void academyLeadSaved() throws Exception {
        when(props.getKey()).thenReturn("secret");
        when(academyLeads.submit(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new com.salonreview.marketing.AcademyLeadService.Outcome(7L, true, true, null));
        String body = "{\"name\":\" Jane Doe \",\"email\":\"jane@example.com\",\"courseSlug\":\"areola-tattoo\","
                + "\"courseName\":\"Areola Tattoo\",\"smsConsent\":true,\"businessId\":1}";

        mvc.perform(post("/api/internal/academy/leads")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true))
                .andExpect(jsonPath("$.id").value(7))
                .andExpect(jsonPath("$.hubspot").value(true));

        org.mockito.ArgumentCaptor<com.salonreview.marketing.AcademyLeadService.AcademyLead> lead =
                org.mockito.ArgumentCaptor.forClass(com.salonreview.marketing.AcademyLeadService.AcademyLead.class);
        verify(academyLeads).submit(org.mockito.ArgumentMatchers.eq(1L), lead.capture());
        org.assertj.core.api.Assertions.assertThat(lead.getValue().name()).isEqualTo("Jane Doe");
        org.assertj.core.api.Assertions.assertThat(lead.getValue().phone()).isNull();
        org.assertj.core.api.Assertions.assertThat(lead.getValue().smsConsent()).isTrue();
        org.assertj.core.api.Assertions.assertThat(lead.getValue().emailConsent()).isFalse();
    }

    @Test
    @DisplayName("academy/leads: no phone and no email -> 400, nothing saved")
    void academyLeadNeedsContact() throws Exception {
        when(props.getKey()).thenReturn("secret");

        mvc.perform(post("/api/internal/academy/leads")
                        .header("X-Internal-Api-Key", "secret")
                        .contentType("application/json").content("{\"name\":\"Jane\",\"businessId\":1}"))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(academyLeads);
    }

    @Test
    @DisplayName("academy/leads: wrong key -> 401")
    void academyLeadWrongKey() throws Exception {
        when(props.getKey()).thenReturn("secret");

        mvc.perform(post("/api/internal/academy/leads")
                        .header("X-Internal-Api-Key", "nope")
                        .contentType("application/json").content("{\"name\":\"Jane\",\"phone\":\"6195550100\"}"))
                .andExpect(status().isUnauthorized());
        org.mockito.Mockito.verifyNoInteractions(academyLeads);
    }
}
