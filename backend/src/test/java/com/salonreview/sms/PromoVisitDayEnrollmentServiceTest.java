package com.salonreview.sms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.salonreview.domain.Business;
import com.salonreview.domain.SameDayRebookingGroupMembership;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.repo.SameDayRebookingGroupMembershipRepository;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

/** A client with a promo booking joins the discount group on the day of the visit, not on the day of booking. Real test database, fake Square. */
@SpringBootTest(properties = "app.promo-auto-discount.enabled=true")
@Transactional
class PromoVisitDayEnrollmentServiceTest {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    private static final String REBOOK_NOTE = "🎁 Same-day rebooking promo — the $10 discount auto-applies at checkout (min. $99 order). Do NOT also apply the manual one.";
    private static final String WINBACK_NOTE = "🎁 Win-back promo — the $5 discount auto-applies at checkout (min. $99 order).";
    private static final String SKIPPED_NOTE = "Promo NOT applied: this client already has the discount on another appointment the same day (once per visit day).";

    @Autowired PromoVisitDayEnrollmentService service;
    @Autowired SameDayRebookingGroupMembershipRepository memberships;
    @Autowired BusinessRepository businesses;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean SquareClientProvider squares;
    @MockitoBean PromoConfigService promoConfig;

    private Long businessId;
    private SquareClient square;
    private final Instant noon = LocalDateTime.of(2026, 12, 14, 12, 0).atZone(LA).toInstant();

    @BeforeEach
    void fixture() {
        businessId = businesses.saveAndFlush(Business.builder().name("Promo test")
                .shortCode("promo-" + UUID.randomUUID()).timezone("America/Los_Angeles").active(true).build()).getId();
        square = mock(SquareClient.class);
        when(squares.forBusiness(businessId)).thenReturn(square);
        when(promoConfig.get(eq(businessId), eq("REBOOK10")))
                .thenReturn(Optional.of(new PromoConfigService.PromoTerms(1000, 9900L, "grp-rebook", true)));
        when(promoConfig.get(eq(businessId), eq("WINBACK5")))
                .thenReturn(Optional.of(new PromoConfigService.PromoTerms(500, 9900L, "grp-winback", true)));
    }

    private void booking(String id, String customer, LocalDateTime start, String status, String note) {
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, seller_note, "
                        + "appointment_segments_json) VALUES (?, ?, ?, ?, ?, ?, '[]'::jsonb)", businessId, id, customer, status,
                java.sql.Timestamp.from(start.atZone(LA).toInstant()), note);
    }

    private static LocalDateTime on(int day, int hour) {
        return LocalDateTime.of(2026, 12, day, hour, 0);
    }

    @Test
    @DisplayName("switched off (the automatic rule gives the amount per line item): nobody is enrolled")
    void switchedOff() {
        booking("B1", "C1", on(14, 15), "ACCEPTED", REBOOK_NOTE);
        PromoVisitDayEnrollmentService off = new PromoVisitDayEnrollmentService(jdbc, memberships, promoConfig, squares, new PromoAutoDiscountSwitch(false));
        assertThat(off.enrollToday(businessId, noon)).isZero();
        verify(square, never()).addCustomerToGroup(any(), any());
    }

    @Test
    @DisplayName("a promo visit today joins the group; the membership runs to the end of the visit day")
    void visitToday() {
        booking("B1", "C1", on(14, 15), "ACCEPTED", REBOOK_NOTE);
        assertThat(service.enrollToday(businessId, noon)).isEqualTo(1);
        verify(square).addCustomerToGroup("C1", "grp-rebook");
        SameDayRebookingGroupMembership m = memberships
                .findFirstByBusinessIdAndSquareCustomerIdAndGroupIdAndRemovedAtIsNullOrderByCreatedAtDesc(businessId, "C1", "grp-rebook").orElseThrow();
        assertThat(m.getExpiresAt()).isEqualTo(on(15, 0).atZone(LA).toInstant());
    }

    @Test
    @DisplayName("a promo visit on another day is left alone until that day")
    void visitOnAnotherDayWaits() {
        booking("B1", "C1", on(22, 12), "ACCEPTED", REBOOK_NOTE);
        booking("B2", "C2", on(13, 12), "ACCEPTED", REBOOK_NOTE);
        assertThat(service.enrollToday(businessId, noon)).isZero();
        verify(square, never()).addCustomerToGroup(any(), any());
        // the day arrives
        Instant dec22 = LocalDateTime.of(2026, 12, 22, 7, 0).atZone(LA).toInstant();
        assertThat(service.enrollToday(businessId, dec22)).isEqualTo(1);
        verify(square).addCustomerToGroup("C1", "grp-rebook");
    }

    @Test
    @DisplayName("cancelled, no-show, plain and 'promo NOT applied' bookings are not enrolled")
    void onlyRealPromoVisits() {
        booking("B1", "C1", on(14, 15), "CANCELLED_BY_CUSTOMER", REBOOK_NOTE);
        booking("B2", "C2", on(14, 16), "NO_SHOW", REBOOK_NOTE);
        booking("B3", "C3", on(14, 17), "ACCEPTED", null);
        booking("B4", "C4", on(14, 18), "ACCEPTED", SKIPPED_NOTE);
        booking("B5", "C5", on(14, 11), "ACCEPTED", "Labor Day promo, booked by Sept 7. Please waive the design charge.");
        assertThat(service.enrollToday(businessId, noon)).isZero();
        verify(square, never()).addCustomerToGroup(any(), any());
    }

    @Test
    @DisplayName("a win-back visit joins the win-back group")
    void winbackGroup() {
        booking("B1", "C1", on(14, 15), "ACCEPTED", WINBACK_NOTE);
        service.enrollToday(businessId, noon);
        verify(square).addCustomerToGroup("C1", "grp-winback");
    }

    @Test
    @DisplayName("running again does not add twice, and a membership that would end before the visit day ends is extended")
    void idempotentAndExtends() {
        booking("B1", "C1", on(14, 15), "ACCEPTED", REBOOK_NOTE);
        memberships.save(SameDayRebookingGroupMembership.builder().businessId(businessId).squareCustomerId("C1")
                .groupId("grp-rebook").expiresAt(on(14, 14).atZone(LA).toInstant()).build());
        assertThat(service.enrollToday(businessId, noon)).isZero();
        verify(square, never()).addCustomerToGroup(any(), any());
        SameDayRebookingGroupMembership m = memberships
                .findFirstByBusinessIdAndSquareCustomerIdAndGroupIdAndRemovedAtIsNullOrderByCreatedAtDesc(businessId, "C1", "grp-rebook").orElseThrow();
        assertThat(m.getExpiresAt()).isEqualTo(on(15, 0).atZone(LA).toInstant());
        // a second tick finds nothing to do
        assertThat(service.enrollToday(businessId, noon)).isZero();
    }

    @Test
    @DisplayName("a Square error leaves the client for the next run instead of recording a membership that does not exist")
    void squareErrorRetried() {
        booking("B1", "C1", on(14, 15), "ACCEPTED", REBOOK_NOTE);
        org.mockito.Mockito.doThrow(new RuntimeException("down")).doNothing().when(square).addCustomerToGroup("C1", "grp-rebook");
        assertThat(service.enrollToday(businessId, noon)).isZero();
        assertThat(memberships.findFirstByBusinessIdAndSquareCustomerIdAndGroupIdAndRemovedAtIsNullOrderByCreatedAtDesc(businessId, "C1", "grp-rebook")).isEmpty();
        assertThat(service.enrollToday(businessId, noon)).isEqualTo(1);
    }

    @Test
    @DisplayName("an unconfigured promo group is skipped without failing the others")
    void missingGroupSkipped() {
        when(promoConfig.get(eq(businessId), eq("WINBACK5"))).thenReturn(Optional.empty());
        booking("B1", "C1", on(14, 15), "ACCEPTED", WINBACK_NOTE);
        booking("B2", "C2", on(14, 16), "ACCEPTED", REBOOK_NOTE);
        assertThat(service.enrollToday(businessId, noon)).isEqualTo(1);
        verify(square).addCustomerToGroup("C2", "grp-rebook");
        verify(square, never()).addCustomerToGroup(eq("C1"), any());
    }
}
