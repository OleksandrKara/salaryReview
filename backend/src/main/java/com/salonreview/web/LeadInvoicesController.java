package com.salonreview.web;

import com.salonreview.config.AppUserPrincipal;
import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.marketing.LeadFollowUpService;
import com.salonreview.marketing.LeadFollowUpService.LeadView;
import com.salonreview.service.UserPermissionService;
import com.salonreview.service.UserPermissionService.LeadsScope;
import com.salonreview.signnow.AgreementCourseCatalog;
import com.salonreview.signnow.AgreementException;
import com.salonreview.signnow.AgreementService;
import com.salonreview.stripe.StripeApi;
import com.salonreview.stripe.StripeConnectionService;
import com.salonreview.stripe.StripeInvoiceException;
import com.salonreview.stripe.StripeInvoiceService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Invoices on the lead card; same access as the agreements there, Academy leads only. */
@RestController
@RequestMapping("/api/leads/{leadId}/invoices")
public class LeadInvoicesController {

    private final StripeInvoiceService invoices;
    private final StripeConnectionService connections;
    private final AgreementService agreements;
    private final AgreementCourseCatalog catalog;
    private final LeadFollowUpService leads;
    private final UserPermissionService permissions;
    private final CurrentBusinessContext business;

    public LeadInvoicesController(StripeInvoiceService invoices, StripeConnectionService connections,
                                  AgreementService agreements, AgreementCourseCatalog catalog, LeadFollowUpService leads,
                                  UserPermissionService permissions, CurrentBusinessContext business) {
        this.invoices = invoices;
        this.connections = connections;
        this.agreements = agreements;
        this.catalog = catalog;
        this.leads = leads;
        this.permissions = permissions;
        this.business = business;
    }

    public record Defaults(String studentName, String studentEmail, BigDecimal deposit, LocalDate today,
                           int balanceDaysBeforeStart, int depositDaysToPay) {
    }

    public record Panel(String blocked, StripeConnectionService.Mode mode, List<String> paymentMethods, Defaults defaults,
                        List<AgreementCourseCatalog.Course> courses, List<AgreementService.Agreement> agreements,
                        List<StripeInvoiceService.Invoice> invoices) {
    }

    private LeadView lead(long id, AppUserPrincipal me) {
        if (me != null && permissions.leadsScope(me.getUserId(), me.getRole(), business.id()) == LeadsScope.ACADEMY
                && !leads.isAcademy(id) && !leads.isOutdated(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such lead");
        }
        LeadView lead = leads.lead(id);
        if (!lead.academy()) {
            throw new StripeInvoiceException(HttpStatus.CONFLICT, "NOT_ACADEMY", "Invoices are only for Academy leads");
        }
        return lead;
    }

    @GetMapping
    public Panel panel(@PathVariable long leadId, @AuthenticationPrincipal AppUserPrincipal me) {
        LeadView lead = lead(leadId, me);
        List<AgreementCourseCatalog.Course> courses;
        try {
            courses = catalog.catalog().courses();
        } catch (AgreementException e) {
            courses = List.of(); // the website list is a convenience: a custom invoice still works
        }
        // Signed agreements first, then the ones waiting for a signature; revoked and declined ones are not offered.
        List<AgreementService.Agreement> usable = agreements.list(business.id(), lead.id()).stream()
                .filter(a -> List.of("SIGNED", "SENT", "VIEWED").contains(a.status()))
                .sorted((a, b) -> Boolean.compare("SIGNED".equals(b.status()), "SIGNED".equals(a.status())))
                .toList();
        return new Panel(invoices.blocked(business.id()), connections.get(business.id()).activeMode(),
                StripeInvoiceService.PAYMENT_METHODS,
                new Defaults(lead.name(), lead.email(), StripeInvoiceService.DEFAULT_DEPOSIT, invoices.today(),
                        StripeInvoiceService.BALANCE_DAYS_BEFORE_START, StripeInvoiceService.DEPOSIT_DAYS_TO_PAY),
                courses, usable, invoices.list(business.id(), lead.id()));
    }

    @PostMapping("/preview")
    public StripeInvoiceService.Preview preview(@PathVariable long leadId, @RequestBody StripeInvoiceService.Form form,
                                                @AuthenticationPrincipal AppUserPrincipal me) {
        return invoices.preview(business.id(), lead(leadId, me).id(), form);
    }

    @PostMapping
    public StripeInvoiceService.Invoice create(@PathVariable long leadId, @RequestBody StripeInvoiceService.Form form,
                                               @AuthenticationPrincipal AppUserPrincipal me) {
        return invoices.create(business.id(), lead(leadId, me).id(), form, name(me));
    }

    @PostMapping("/{id}/send")
    public StripeInvoiceService.Invoice send(@PathVariable long leadId, @PathVariable long id,
                                             @AuthenticationPrincipal AppUserPrincipal me) {
        return invoices.send(business.id(), lead(leadId, me).id(), id, name(me));
    }

    @PostMapping("/{id}/void")
    public StripeInvoiceService.Invoice voidInvoice(@PathVariable long leadId, @PathVariable long id,
                                                    @AuthenticationPrincipal AppUserPrincipal me) {
        return invoices.voidInvoice(business.id(), lead(leadId, me).id(), id, name(me));
    }

    @PostMapping("/{id}/refresh")
    public StripeInvoiceService.Invoice refresh(@PathVariable long leadId, @PathVariable long id,
                                                @AuthenticationPrincipal AppUserPrincipal me) {
        return invoices.refresh(business.id(), lead(leadId, me).id(), id);
    }

    private static String name(AppUserPrincipal me) {
        return me == null ? null : me.getUsername();
    }

    @ExceptionHandler(StripeInvoiceException.class)
    public ResponseEntity<Map<String, Object>> handle(StripeInvoiceException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code", e.code(), "message", e.getMessage()));
    }

    @ExceptionHandler(StripeApi.LiveWriteRefusedException.class)
    public ResponseEntity<Map<String, Object>> handle(StripeApi.LiveWriteRefusedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "LIVE", "message", e.getMessage()));
    }
}
