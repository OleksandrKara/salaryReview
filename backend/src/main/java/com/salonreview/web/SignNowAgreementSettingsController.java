package com.salonreview.web;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.signnow.AgreementCourseCatalog;
import com.salonreview.signnow.AgreementDocuments;
import com.salonreview.signnow.AgreementException;
import com.salonreview.signnow.AgreementReminderService;
import com.salonreview.signnow.AgreementTrialService;
import com.salonreview.signnow.SignNowException;
import com.salonreview.signnow.SignNowInviteUsageService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** OWNER-only (under {@code /api/owner/**}): the test agreement. */
@RestController
@RequestMapping("/api/owner/settings/signnow/agreement")
public class SignNowAgreementSettingsController {

    private final AgreementCourseCatalog catalog;
    private final AgreementDocuments documents;
    private final AgreementTrialService trials;
    private final SignNowInviteUsageService usage;
    private final CurrentBusinessContext business;
    private final AgreementReminderService reminders;

    public SignNowAgreementSettingsController(AgreementCourseCatalog catalog, AgreementDocuments documents,
                                              AgreementTrialService trials, SignNowInviteUsageService usage,
                                              CurrentBusinessContext business, AgreementReminderService reminders) {
        this.reminders = reminders;
        this.catalog = catalog;
        this.documents = documents;
        this.trials = trials;
        this.usage = usage;
        this.business = business;
    }

    public record CourseOption(String slug, String name) {
    }

    /** {@code catalogProblem} says why the course list of the website could not be read. */
    public record AgreementSettings(boolean connected, List<CourseOption> courses, String catalogProblem,
                                    SignNowInviteUsageService.Usage invites, AgreementTrialService.Trial trial) {
    }

    @GetMapping
    public AgreementSettings get() {
        List<CourseOption> courses = List.of();
        String catalogProblem = null;
        try {
            courses = catalog.catalog().courses().stream().map(c -> new CourseOption(c.slug(), c.name())).toList();
        } catch (AgreementException e) {
            catalogProblem = e.getMessage();
        }
        return new AgreementSettings(documents.connected(business.id()), courses, catalogProblem,
                usage.usage(business.id()), trials.get(business.id()));
    }

    /** The Telegram reminder for agreements that were sent and not signed. */
    @GetMapping("/reminder")
    public AgreementReminderService.Settings reminder() {
        return reminders.get(business.id());
    }

    @PutMapping("/reminder")
    public AgreementReminderService.Settings saveReminder(@RequestBody AgreementReminderService.Settings body) {
        return reminders.save(business.id(), body);
    }

    @PostMapping("/trial")
    public AgreementSettings createTrial(@RequestParam(required = false) String course) {
        trials.create(business.id(), course);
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
