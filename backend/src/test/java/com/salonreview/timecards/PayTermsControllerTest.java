package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.timecards.PayTermsController.TermsRequest;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class PayTermsControllerTest {

    private PayTermsService terms;
    private PayTermsController controller;

    @BeforeEach
    void setUp() {
        CurrentBusinessContext business = mock(CurrentBusinessContext.class);
        when(business.id()).thenReturn(1L);
        terms = mock(PayTermsService.class);
        when(terms.minimumWageCents(any(LocalDate.class))).thenReturn(1835);
        when(terms.latest(anyLong(), anyLong())).thenReturn(Optional.empty());
        controller = new PayTermsController(business, terms);
    }

    @Test
    void noTermsYetIsReportedAsNotSetWithTheMinimumWage() {
        var v = controller.get(8L);
        assertThat(v.set()).isFalse();
        assertThat(v.minimumWageCents()).isEqualTo(1835);
    }

    @Test
    void savingPassesTheDefaultsForTheBonusAndBasis() {
        controller.put(8L, new TermsRequest(new BigDecimal("0.42"), 1850, null, null, null, null, "2027-01-16"));
        verify(terms).start(eq(1L), eq(8L), eq(new BigDecimal("0.42")), eq(1850), eq(30), eq(1000), eq((BigDecimal) null),
                eq("GROSS"), eq(LocalDate.of(2027, 1, 16)));
    }

    @Test
    void missingOrBadFieldsAreRejectedBeforeTheService() {
        assertThatThrownBy(() -> controller.put(8L, new TermsRequest(null, 1850, 30, 1000, null, "GROSS", "2027-01-16")))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.put(8L, new TermsRequest(new BigDecimal("0.42"), 1850, 30, 1000, null, "GROSS", "not a date")))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.put(8L, new TermsRequest(new BigDecimal("0.42"), null, 30, 1000, null, "GROSS", "2027-01-16")))
                .isInstanceOf(ResponseStatusException.class);
    }
}
