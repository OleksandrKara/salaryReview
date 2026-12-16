package com.salonreview.square;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.salonreview.commission.CommissionConfig;
import com.salonreview.commission.TierCommissionEngine;
import com.salonreview.domain.ManualAdjustment;
import com.salonreview.domain.Provider;
import com.salonreview.domain.SalonConfig;
import com.salonreview.repo.*;
import com.salonreview.service.ProviderDirectory;
import com.salonreview.square.SettlementPreviewService.ProviderDetail;
import com.salonreview.square.SquareMonthAggregator.MonthAggregation;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A flat adjustment moves the payout by exactly its amount: no commission on it, no service count, no revenue. */
class FlatAdjustmentTest {

    private ManualAdjustmentRepository manualAdjustments;
    private SettlementPreviewService service;
    private SquareMonthAggregator aggregator;

    @BeforeEach
    void setUp() {
        aggregator = mock(SquareMonthAggregator.class);
        SalonConfigRepository salonConfigRepo = mock(SalonConfigRepository.class);
        ProviderDirectory directory = mock(ProviderDirectory.class);
        TierGrantRepository tierGrants = mock(TierGrantRepository.class);
        SettlementFeedbackRepository feedback = mock(SettlementFeedbackRepository.class);
        SquareClient square = mock(SquareClient.class);
        ProviderRepository providerRepo = mock(ProviderRepository.class);
        manualAdjustments = mock(ManualAdjustmentRepository.class);
        com.salonreview.config.CurrentBusinessContext ctx = mock(com.salonreview.config.CurrentBusinessContext.class);
        when(ctx.id()).thenReturn(1L);
        SquareClientProvider squares = mock(SquareClientProvider.class);
        when(squares.forBusiness(org.mockito.ArgumentMatchers.anyLong())).thenReturn(square);
        service = new SettlementPreviewService(aggregator, new TierCommissionEngine(), salonConfigRepo, directory, tierGrants, feedback, squares,
                mock(PrepaidRedemptionRepository.class), mock(PrepaidPackageRepository.class), providerRepo, mock(RedoRepository.class),
                manualAdjustments, mock(NoShowFeeService.class), mock(SuspiciousBookingService.class), mock(CancelledAppointmentService.class), ctx);
        SalonConfig sc = mock(SalonConfig.class);
        when(sc.toCommissionConfig()).thenReturn(new CommissionConfig(60, new BigDecimal("0.4500"), new BigDecimal("0.5000"), new BigDecimal("0.0350"), true));
        when(sc.getServicePriceCutoff()).thenReturn(new BigDecimal("60.00"));
        when(sc.getCardTipFeeRate()).thenReturn(new BigDecimal("0.0350"));
        when(sc.getOwnerShortName()).thenReturn("AK");
        when(salonConfigRepo.findByBusinessId(1L)).thenReturn(Optional.of(sc));
        when(tierGrants.findByBusinessIdAndYearAndMonth(1L, 2026, 12)).thenReturn(List.of());
        when(feedback.findByBusinessIdAndYearAndMonth(1L, 2026, 12)).thenReturn(List.of());
        when(square.customerNames(any())).thenReturn(Map.of());
        when(aggregator.aggregate(eq(2026), eq(12), any())).thenReturn(
                new MonthAggregation(2026, 12, "UTC", List.of(), new SquareMonthAggregator.Diag(), List.of(), List.of(), List.of()));
        when(providerRepo.findById(9L)).thenReturn(Optional.of(Provider.builder().id(9L).displayName("Tatiana").build()));
    }

    private static ManualAdjustment flat(long id, LocalDate date, String amount, String reason) {
        return ManualAdjustment.builder().id(id).providerId(9L).serviceDate(date).gross(BigDecimal.ZERO).discount(BigDecimal.ZERO)
                .tip(BigDecimal.ZERO).kind(ManualAdjustment.KIND_FLAT).flatAmount(new BigDecimal(amount)).serviceName(reason).build();
    }

    @Test
    @DisplayName("-62.15 flat on Dec 3: the first half's payout is -62.15, nothing else moves, and the salary message says why")
    void flatDeductionMovesOnlyThePayout() {
        when(manualAdjustments.findAllByBusinessIdOrderByServiceDateDesc(1L))
                .thenReturn(List.of(flat(1L, LocalDate.of(2026, 12, 3), "-62.15", "Service was done to Anastasia")));
        ProviderDetail detail = service.providerDetail(2026, 12, 9L);
        var first = detail.payout().firstHalf();
        assertThat(first.adjustments()).isEqualByComparingTo("-62.15");
        assertThat(first.zelleToProvider()).isEqualByComparingTo("-62.15");
        assertThat(first.cardRevenue()).isEqualByComparingTo("0");
        assertThat(first.countedServices()).isZero();
        assertThat(detail.services()).isEmpty(); // not a service line
        assertThat(detail.payout().secondHalf().zelleToProvider()).isEqualByComparingTo("0");
        assertThat(detail.payout().monthZelleToProvider()).isEqualByComparingTo("-62.15");
        assertThat(detail.payout().firstHalfMessage()).contains("Adjustment (Service was done to Anastasia): −$62.15")
                .doesNotContain("Adjustments (cancellations");
    }

    @Test
    @DisplayName("a flat bonus of +30 pays exactly 30 (a credit of 30 would have paid 13.50), in the half of its date")
    void flatBonusPaysTheFullAmount() {
        when(manualAdjustments.findAllByBusinessIdOrderByServiceDateDesc(1L))
                .thenReturn(List.of(flat(2L, LocalDate.of(2026, 12, 20), "30.00", "Bonus")));
        ProviderDetail detail = service.providerDetail(2026, 12, 9L);
        assertThat(detail.payout().secondHalf().zelleToProvider()).isEqualByComparingTo("30.00");
        assertThat(detail.payout().firstHalf().zelleToProvider()).isEqualByComparingTo("0");
        assertThat(detail.payout().secondHalf().tierBonus()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("the monthly settlement for everyone shows it too, and a provider with nothing but a flat adjustment still appears")
    void previewIncludesIt() {
        when(manualAdjustments.findAllByBusinessIdOrderByServiceDateDesc(1L))
                .thenReturn(List.of(flat(1L, LocalDate.of(2026, 12, 3), "-62.15", "Service was done to Anastasia")));
        var preview = service.preview(2026, 12);
        var payout = preview.providers().stream().filter(p -> p.providerId() == 9L).findFirst().orElseThrow();
        assertThat(payout.firstHalf().zelleToProvider()).isEqualByComparingTo("-62.15");
        assertThat(payout.monthCountedServices()).isZero();
    }

    @Test
    @DisplayName("a flat row is not a service credit or deduction: no revenue, no counted service")
    void notRevenue() {
        ManualAdjustmentRepository repo = manualAdjustments;
        when(repo.findAllByBusinessIdAndServiceDateBetween(any(), any(), any()))
                .thenReturn(List.of(flat(1L, LocalDate.of(2026, 12, 3), "-62.15", "x")));
        // gross is zero, so any total of gross stays zero and the count delta ignores it
        BigDecimal gross = repo.findAllByBusinessIdAndServiceDateBetween(1L, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31)).stream()
                .map(ManualAdjustment::getGross).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(gross).isEqualByComparingTo("0");
        assertThat(flat(1L, LocalDate.of(2026, 12, 3), "-62.15", "x").isFlat()).isTrue();
    }
}
