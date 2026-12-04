package com.salonreview.web;

import com.salonreview.config.AppUserPrincipal;
import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.marketing.LeadFollowUpService;
import com.salonreview.marketing.LeadFollowUpService.LeadView;
import com.salonreview.service.UserPermissionService;
import com.salonreview.service.UserPermissionService.LeadsScope;
import com.salonreview.signnow.AgreementCourseCatalog;
import com.salonreview.signnow.AgreementDocuments;
import com.salonreview.signnow.AgreementException;
import com.salonreview.signnow.AgreementService;
import com.salonreview.signnow.SignNowException;
import com.salonreview.signnow.SignNowInviteUsageService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Enrollment agreements on the lead card; same access as the other lead endpoints
 * ({@code /api/leads/**} in SecurityConfig), Academy leads only. */
@RestController
@RequestMapping("/api/leads/{leadId}/agreements")
public class LeadAgreementsController {

    private final AgreementService agreements;
    private final AgreementDocuments documents;
    private final SignNowInviteUsageService usage;
    private final LeadFollowUpService leads;
    private final UserPermissionService permissions;
    private final CurrentBusinessContext business;
    private final AgreementCourseCatalog catalog;

    public LeadAgreementsController(AgreementService agreements, AgreementDocuments documents,
                                    SignNowInviteUsageService usage, LeadFollowUpService leads,
                                    UserPermissionService permissions, CurrentBusinessContext business,
                                    AgreementCourseCatalog catalog) {
        this.agreements = agreements;
        this.documents = documents;
        this.usage = usage;
        this.leads = leads;
        this.permissions = permissions;
        this.business = business;
        this.catalog = catalog;
    }

    public record Defaults(String studentName, String studentEmail, BigDecimal deposit, LocalDate today,
                           int balanceDaysBeforeStart) {
    }

    /** Everything the block on the lead card needs. {@code problem} says why nothing can be created.
     * {@code courses} come from the website; {@code courseDate} is the day they were read. */
    public record Panel(String problem, SignNowInviteUsageService.Usage invites,
                        List<AgreementCourseCatalog.Course> courses, LocalDate courseDate, Defaults defaults,
                        List<AgreementService.Agreement> agreements) {
    }

    private LeadView lead(long id, AppUserPrincipal me) {
        if (me != null && permissions.leadsScope(me.getUserId(), me.getRole(), business.id()) == LeadsScope.ACADEMY
                && !leads.isAcademy(id) && !leads.isOutdated(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such lead");
        }
        LeadView lead = leads.lead(id);
        if (!lead.academy()) {
            throw new AgreementException(HttpStatus.CONFLICT, "NOT_ACADEMY",
                    "Agreements are only for Academy leads");
        }
        return lead;
    }

    @GetMapping
    public Panel panel(@PathVariable long leadId, @AuthenticationPrincipal AppUserPrincipal me) {
        LeadView lead = lead(leadId, me);
        String problem = null;
        List<AgreementCourseCatalog.Course> courses = List.of();
        LocalDate courseDate = null;
        try {
            documents.requireConnected(business.id());
            AgreementCourseCatalog.Catalog current = catalog.catalog();
            courses = current.courses();
            courseDate = LocalDate.ofInstant(current.fetchedAt(), java.time.ZoneId.of("America/Los_Angeles"));
        } catch (AgreementException e) {
            problem = e.code();
        }
        SignNowInviteUsageService.Usage invites = usage.usage(business.id());
        if (problem == null && invites.blocked()) problem = "LIMIT";
        return new Panel(problem, invites, courses, courseDate,
                new Defaults(lead.name(), lead.email(), AgreementService.DEFAULT_DEPOSIT, agreements.today(),
                        AgreementService.BALANCE_DAYS_BEFORE_START),
                agreements.list(business.id(), lead.id()));
    }

    @PostMapping("/preview")
    public AgreementService.Terms preview(@PathVariable long leadId, @RequestBody AgreementService.Form form,
                                          @AuthenticationPrincipal AppUserPrincipal me) {
        lead(leadId, me);
        return agreements.terms(form);
    }

    @PostMapping
    public AgreementService.Agreement create(@PathVariable long leadId, @RequestBody AgreementService.Form form,
                                             @AuthenticationPrincipal AppUserPrincipal me) {
        LeadView lead = lead(leadId, me);
        return agreements.create(business.id(), lead.id(), form, me == null ? null : me.getUsername());
    }

    @GetMapping("/{id}")
    public AgreementService.Agreement get(@PathVariable long leadId, @PathVariable long id,
                                          @AuthenticationPrincipal AppUserPrincipal me) {
        return agreements.get(business.id(), lead(leadId, me).id(), id);
    }

    @PostMapping("/{id}/refresh")
    public AgreementService.Agreement refresh(@PathVariable long leadId, @PathVariable long id,
                                              @AuthenticationPrincipal AppUserPrincipal me) {
        return agreements.refresh(business.id(), lead(leadId, me).id(), id);
    }

    @PostMapping("/{id}/void")
    public AgreementService.Agreement revoke(@PathVariable long leadId, @PathVariable long id,
                                             @AuthenticationPrincipal AppUserPrincipal me) {
        return agreements.revoke(business.id(), lead(leadId, me).id(), id, me == null ? null : me.getUsername());
    }

    @GetMapping("/{id}/pdf")
    public ResponseEntity<byte[]> pdf(@PathVariable long leadId, @PathVariable long id,
                                      @AuthenticationPrincipal AppUserPrincipal me) {
        byte[] pdf = agreements.signedPdf(business.id(), lead(leadId, me).id(), id);
        if (pdf == null) throw new AgreementException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No signed PDF");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"enrollment-agreement-" + id + ".pdf\"")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(pdf);
    }

    @ExceptionHandler(AgreementException.class)
    public ResponseEntity<Map<String, Object>> handle(AgreementException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code", e.code(), "message", e.getMessage()));
    }

    @ExceptionHandler(SignNowException.class)
    public ResponseEntity<Map<String, Object>> handle(SignNowException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("code", "SIGNNOW", "message", e.getMessage()));
    }
}
