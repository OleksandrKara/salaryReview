package com.salonreview.web;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.domain.SignNowConnection;
import com.salonreview.repo.SignNowConnectionRepository;
import com.salonreview.signnow.AgreementDocuments;
import com.salonreview.signnow.AgreementException;
import com.salonreview.signnow.AgreementTrialService;
import com.salonreview.signnow.SignNowException;
import com.salonreview.signnow.SignNowInviteUsageService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;

/** OWNER-only (under {@code /api/owner/**}): the agreement template and the test agreement. */
@RestController
@RequestMapping("/api/owner/settings/signnow/agreement")
public class SignNowAgreementSettingsController {

    private final SignNowConnectionRepository connections;
    private final AgreementDocuments documents;
    private final AgreementTrialService trials;
    private final SignNowInviteUsageService usage;
    private final CurrentBusinessContext business;

    public SignNowAgreementSettingsController(SignNowConnectionRepository connections, AgreementDocuments documents,
                                              AgreementTrialService trials, SignNowInviteUsageService usage,
                                              CurrentBusinessContext business) {
        this.connections = connections;
        this.documents = documents;
        this.trials = trials;
        this.usage = usage;
        this.business = business;
    }

    public record AgreementSettings(boolean templateCreated, boolean templateCurrent, Instant templateCreatedAt,
                                    SignNowInviteUsageService.Usage invites, AgreementTrialService.Trial trial) {
    }

    @GetMapping
    public AgreementSettings get() {
        SignNowConnection c = connections.findById(business.id()).orElse(null);
        return new AgreementSettings(c != null && c.getAgreementTemplateId() != null,
                c != null && documents.templateCurrent(c), c == null ? null : c.getAgreementTemplateCreatedAt(),
                usage.usage(business.id()), trials.get(business.id()));
    }

    @PostMapping("/template")
    public AgreementSettings template() {
        documents.createTemplate(business.id());
        return get();
    }

    @PostMapping("/trial")
    public AgreementSettings createTrial() {
        trials.create(business.id());
        return get();
    }

    @PostMapping("/trial/check")
    public AgreementSettings checkTrial() {
        trials.check(business.id());
        return get();
    }

    @DeleteMapping("/trial")
    public AgreementSettings deleteTrial() {
        trials.cleanUp(business.id());
        return get();
    }

    @ExceptionHandler(AgreementException.class)
    public ResponseEntity<Map<String, Object>> handle(AgreementException e) {
        return ResponseEntity.status(e.status()).header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body(Map.of("code", e.code(), "message", e.getMessage()));
    }

    @ExceptionHandler(SignNowException.class)
    public ResponseEntity<Map<String, Object>> handle(SignNowException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("code", "SIGNNOW", "message", e.getMessage()));
    }
}
