package com.salonreview.square;

import com.salonreview.domain.ManualAdjustment;
import com.salonreview.repo.ManualAdjustmentRepository;
import com.salonreview.repo.ProviderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-08-19 cross-tenant fix (security-review pass): {@code create()}'s provider check and
 * {@code delete()} both used business-unscoped lookups ({@code providers.existsById},
 * {@code adjustments.existsById}/{@code deleteById}) — any business's OWNER could credit or
 * deduct commission on another business's provider, or delete another business's manual
 * adjustment, by guessing/supplying a foreign id. {@code list()}/the totals methods were already
 * correctly scoped.
 */
class ManualAdjustmentServiceTest {

    private static final Long BUSINESS_ID = 1L;

    private ManualAdjustmentRepository adjustments;
    private ProviderRepository providers;
    private ManualAdjustmentService service;

    @BeforeEach
    void setUp() {
        adjustments = mock(ManualAdjustmentRepository.class);
        providers = mock(ProviderRepository.class);
        com.salonreview.config.CurrentBusinessContext currentBusinessContext =
                mock(com.salonreview.config.CurrentBusinessContext.class);
        when(currentBusinessContext.id()).thenReturn(BUSINESS_ID);
        service = new ManualAdjustmentService(adjustments, providers, currentBusinessContext,
                mock(SettlementPreviewService.class));
    }

    @Test
    @DisplayName("2026-08-19 cross-tenant fix: create() rejects a provider belonging to another business")
    void createRejectsAnotherBusinessesProvider() {
        // The OLD unscoped lookup would have found this provider (it genuinely exists — just under
        // a different business) — stubbing it as found is what makes this a real proof rather than
        // a coincidental pass against Mockito's unstubbed-false default (confirmed by the revert
        // test below, which fails without this stub in place on the pre-fix code).
        when(providers.existsById(5L)).thenReturn(true);
        when(providers.existsByIdAndBusinessId(5L, BUSINESS_ID)).thenReturn(false);
        var req = new ManualAdjustmentService.CreateRequest(5L, LocalDate.of(2026, 5, 1),
                new BigDecimal("100.00"), null, null, null);

        assertThatThrownBy(() -> service.create(req, "manager"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("no such provider");

        verify(adjustments, never()).save(any());
    }

    @Test
    @DisplayName("2026-08-19 cross-tenant fix: delete() 404s for an adjustment belonging to another business")
    void deleteRejectsAnotherBusinessesAdjustment() {
        // Same reasoning as above: the OLD existsById lookup would have found this row.
        when(adjustments.existsById(9L)).thenReturn(true);
        when(adjustments.findByIdAndBusinessId(9L, BUSINESS_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.delete(9L))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("no such adjustment");

        verify(adjustments, never()).delete(any());
        verify(adjustments, never()).deleteById(any());
    }

    @Test
    @DisplayName("delete() succeeds for an adjustment of the caller's own business")
    void deleteSucceedsForOwnBusiness() {
        ManualAdjustment adj = ManualAdjustment.builder().id(9L).providerId(5L)
                .serviceDate(LocalDate.of(2026, 5, 1)).gross(new BigDecimal("100.00"))
                .discount(BigDecimal.ZERO).tip(BigDecimal.ZERO).build();
        when(adjustments.findByIdAndBusinessId(9L, BUSINESS_ID)).thenReturn(Optional.of(adj));

        service.delete(9L);

        verify(adjustments).delete(adj);
    }

    private ManualAdjustmentService.CreateRequest flatRequest(Long provider, String amount, String reason) {
        return new ManualAdjustmentService.CreateRequest(provider, LocalDate.of(2026, 12, 3), null, null, null, reason,
                ManualAdjustment.KIND_FLAT, amount == null ? null : new BigDecimal(amount));
    }

    @Test
    @DisplayName("flat adjustment: saved with zero gross, the signed amount and a reason; the provider must be of this business")
    void flatIsSavedWithoutGross() {
        when(providers.existsByIdAndBusinessId(9L, BUSINESS_ID)).thenReturn(true);
        when(adjustments.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var view = service.create(flatRequest(9L, "-62.15", " Service was done to Anastasia "), "owner");
        org.mockito.ArgumentCaptor<ManualAdjustment> saved = org.mockito.ArgumentCaptor.forClass(ManualAdjustment.class);
        verify(adjustments).save(saved.capture());
        assertThat(saved.getValue().getKind()).isEqualTo("FLAT");
        assertThat(saved.getValue().getGross()).isEqualByComparingTo("0");
        assertThat(saved.getValue().getFlatAmount()).isEqualByComparingTo("-62.15");
        assertThat(saved.getValue().getServiceName()).isEqualTo("Service was done to Anastasia");
        assertThat(view.kind()).isEqualTo("FLAT");
        assertThat(view.flatAmount()).isEqualByComparingTo("-62.15");

        when(providers.existsByIdAndBusinessId(5L, BUSINESS_ID)).thenReturn(false);
        assertThatThrownBy(() -> service.create(flatRequest(5L, "10", "x"), "owner")).hasMessageContaining("no such provider");
    }

    @Test
    @DisplayName("flat adjustment: needs a reason, a nonzero amount and not more than $5,000")
    void flatValidation() {
        when(providers.existsByIdAndBusinessId(9L, BUSINESS_ID)).thenReturn(true);
        assertThatThrownBy(() -> service.create(flatRequest(9L, "-10", " "), "owner")).hasMessageContaining("reason is required");
        assertThatThrownBy(() -> service.create(flatRequest(9L, "0", "x"), "owner")).hasMessageContaining("nonzero amount");
        assertThatThrownBy(() -> service.create(flatRequest(9L, null, "x"), "owner")).hasMessageContaining("nonzero amount");
        assertThatThrownBy(() -> service.create(flatRequest(9L, "5000.01", "x"), "owner")).hasMessageContaining("more than $5,000");
        assertThatThrownBy(() -> service.create(flatRequest(null, "10", "x"), "owner")).hasMessageContaining("provider, date");
        verify(adjustments, never()).save(any());
    }
}
