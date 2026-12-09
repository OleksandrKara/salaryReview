package com.salonreview.web;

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
