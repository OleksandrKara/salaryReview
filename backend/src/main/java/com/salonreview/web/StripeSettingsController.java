package com.salonreview.web;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.stripe.StripeConnectionService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** OWNER-only (under {@code /api/owner/**}): the Stripe keys of the calling business. Responses carry masks only. */
@RestController
@RequestMapping("/api/owner/settings/stripe")
public class StripeSettingsController {

    private final StripeConnectionService service;
    private final CurrentBusinessContext business;

    public StripeSettingsController(StripeConnectionService service, CurrentBusinessContext business) {
        this.service = service;
        this.business = business;
    }

    public record SettingsRequest(StripeConnectionService.Mode activeMode, String testKey, String liveKey) {
        @Override
        public String toString() {
            return "SettingsRequest[activeMode=" + activeMode + ", keys hidden]";
        }
    }

    public record TestResponse(StripeConnectionService.CheckResult result, StripeConnectionService.Settings settings) {
    }

    @GetMapping
    public StripeConnectionService.Settings get() {
        return service.get(business.id());
    }

    @PutMapping
    public StripeConnectionService.Settings update(@RequestBody SettingsRequest body) {
        return service.save(business.id(), new StripeConnectionService.Update(body.activeMode(), body.testKey(), body.liveKey()));
    }

    @PostMapping("/test")
    public TestResponse test() {
        StripeConnectionService.CheckResult result = service.check(business.id());
        return new TestResponse(result, service.get(business.id()));
    }

    /** The reasons written in the service are for the owner and never contain a key. */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handle(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .body(Map.of("status", e.getStatusCode().value(), "message", e.getReason() == null ? "Request failed" : e.getReason()));
    }
}
