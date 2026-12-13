package com.salonreview.web;

import com.salonreview.config.AppUserPrincipal;
import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.deposit.DepositInvoiceService;
import com.salonreview.marketing.LeadFollowUpService;
import com.salonreview.marketing.LeadFollowUpService.LeadView;
import com.salonreview.service.UserPermissionService;
import com.salonreview.service.UserPermissionService.LeadsScope;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** The PMU deposit as a Square invoice, from the lead card and from Messages. Procedure leads only; the Academy has its own invoices. */
@RestController
@RequestMapping("/api/leads")
public class LeadDepositInvoiceController {

    private final DepositInvoiceService deposits;
    private final LeadFollowUpService leads;
    private final UserPermissionService permissions;
    private final CurrentBusinessContext business;

    public LeadDepositInvoiceController(DepositInvoiceService deposits, LeadFollowUpService leads, UserPermissionService permissions,
                                        CurrentBusinessContext business) {
        this.deposits = deposits;
        this.leads = leads;
        this.permissions = permissions;
        this.business = business;
    }

    /** Whether this business sends deposit invoices at all, so the button is only offered where it works. */
    @GetMapping("/deposit-invoice-availability")
    public Map<String, Boolean> availability() {
        return Map.of("enabled", deposits.enabled(business.id()));
    }

    @GetMapping("/{leadId}/deposit-invoice")
    public DepositInvoiceService.Panel panel(@PathVariable long leadId, @AuthenticationPrincipal AppUserPrincipal me) {
        LeadView lead = lead(leadId, me);
        return deposits.panel(business.id(), lead.id(), lead.name(), lead.email(), lead.squareCustomerId());
    }

    @PostMapping("/{leadId}/deposit-invoice")
    public DepositInvoiceService.Invoice send(@PathVariable long leadId, @RequestBody DepositInvoiceService.Send body,
                                              @AuthenticationPrincipal AppUserPrincipal me) {
        LeadView lead = lead(leadId, me);
        return deposits.send(business.id(), lead.id(), lead.squareCustomerId(), lead.email(), body, name(me));
    }

    @PostMapping("/{leadId}/deposit-invoice/{id}/cancel")
    public DepositInvoiceService.Invoice cancel(@PathVariable long leadId, @PathVariable long id, @AuthenticationPrincipal AppUserPrincipal me) {
        LeadView lead = lead(leadId, me);
        return deposits.cancel(business.id(), lead.id(), id, name(me));
    }

    private LeadView lead(long id, AppUserPrincipal me) {
        if (!deposits.enabled(business.id())) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Deposit invoices are not switched on");
        if (me != null && permissions.leadsScope(me.getUserId(), me.getRole(), business.id()) == LeadsScope.ACADEMY
                && !leads.isAcademy(id) && !leads.isOutdated(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such lead");
        }
        LeadView lead = leads.lead(id);
        if (lead.academy()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This is an Academy student. Academy invoices are sent from the lead card");
        }
        return lead;
    }

    private static String name(AppUserPrincipal me) {
        return me == null ? null : me.getUsername();
    }
}
