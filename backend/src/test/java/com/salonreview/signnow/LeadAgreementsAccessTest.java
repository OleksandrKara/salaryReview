package com.salonreview.signnow;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.marketing.LeadFollowUpService;
import com.salonreview.marketing.LeadFollowUpService.LeadView;
import com.salonreview.service.UserPermissionService;
import com.salonreview.web.LeadAgreementsController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class LeadAgreementsAccessTest {

    @Test
    @DisplayName("a lead without the Academy tag gets no agreements and SignNow is not touched")
    void academyOnly() {
        AgreementService agreements = mock(AgreementService.class);
        AgreementDocuments documents = mock(AgreementDocuments.class);
        LeadFollowUpService leads = mock(LeadFollowUpService.class);
        LeadView lead = mock(LeadView.class);
        when(leads.lead(7L)).thenReturn(lead);
        LeadAgreementsController controller = new LeadAgreementsController(agreements, documents,
                mock(SignNowInviteUsageService.class), leads, mock(UserPermissionService.class),
                mock(CurrentBusinessContext.class), mock(AgreementCourseCatalog.class));

        assertThatThrownBy(() -> controller.panel(7L, null)).isInstanceOf(AgreementException.class)
                .hasMessageContaining("only for Academy leads");
        assertThatThrownBy(() -> controller.create(7L, null, null)).isInstanceOf(AgreementException.class);
        verifyNoInteractions(agreements, documents);
    }
}
