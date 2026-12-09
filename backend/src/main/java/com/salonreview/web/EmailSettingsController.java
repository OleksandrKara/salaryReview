package com.salonreview.web;

import java.util.Map;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.ResponseEntity;
import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.email.EmailConnectionService;
import org.springframework.web.bind.annotation.*;

/** OWNER-only (under {@code /api/owner/**}): the mailbox of the calling business. Responses never carry secrets. */
@RestController
@RequestMapping("/api/owner/settings/email")
public class EmailSettingsController {

    private final EmailConnectionService service;
    private final CurrentBusinessContext business;

    public EmailSettingsController(EmailConnectionService service, CurrentBusinessContext business) {
        this.service = service;
        this.business = business;
    }

    /** The reason has to reach the screen: Spring leaves it out of the error body by default. */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> refused(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", e.getReason() == null ? "Request failed" : e.getReason()));
    }

    public record TestResponse(EmailConnectionService.CheckResult result, EmailConnectionService.Settings settings) {
    }

    @GetMapping
    public EmailConnectionService.Settings get() {
        return service.get(business.id());
    }

    @PutMapping
    public EmailConnectionService.Settings update(@RequestBody EmailConnectionService.Update body) {
        return service.save(business.id(), body);
    }

    @PostMapping("/test")
    public TestResponse test() {
        EmailConnectionService.CheckResult result = service.check(business.id());
        return new TestResponse(result, service.get(business.id()));
    }
}
