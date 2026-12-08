package com.salonreview.web;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.stripe.StripeConnectionService;
import com.salonreview.stripe.StripeHistoryService;
import com.salonreview.stripe.BalanceDueReminderService;
import com.salonreview.stripe.StripeReminderService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/** OWNER-only (under {@code /api/owner/**}): the Stripe keys of the calling business. Responses carry masks only. */
@RestController
@RequestMapping("/api/owner/settings/stripe")
public class StripeSettingsController {

    private final StripeConnectionService service;
    private final CurrentBusinessContext business;

    private final StripeHistoryService history;
    private final StripeReminderService reminders;
    private final BalanceDueReminderService balances;

    public StripeSettingsController(StripeConnectionService service, CurrentBusinessContext business,
                                    StripeHistoryService history, StripeReminderService reminders, BalanceDueReminderService balances) {
        this.balances = balances;
        this.reminders = reminders;
        this.history = history;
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

    public record LiveInvoicesRequest(boolean enabled) {
    }

    /** The owner's switch for invoices to real students. */
    @PutMapping("/live-invoices")
    public StripeConnectionService.Settings liveInvoices(@RequestBody LiveInvoicesRequest body) {
        return service.setLiveInvoices(business.id(), body.enabled());
    }

    @PostMapping("/test")
    public TestResponse test() {
        StripeConnectionService.CheckResult result = service.check(business.id());
        return new TestResponse(result, service.get(business.id()));
    }

    /** Reads past payments from Stripe (never writes there) into the lead timelines. */
    @PostMapping("/import")
    public StripeHistoryService.Report importHistory() {
        return history.importHistory(business.id());
    }

    @GetMapping("/unmatched")
    public List<StripeHistoryService.Unmatched> unmatched() {
        return history.unmatched(business.id());
    }

    public record WebhookRequest(String testSecret, String liveSecret) {
        @Override
        public String toString() {
            return "WebhookRequest[secrets hidden]";
        }
    }

    @GetMapping("/webhook")
    public StripeConnectionService.Webhook webhook() {
        return service.webhook(business.id());
    }

    @PutMapping("/webhook")
    public StripeConnectionService.Webhook saveWebhook(@RequestBody WebhookRequest body) {
        return service.saveWebhook(business.id(), body.testSecret(), body.liveSecret());
    }

    @GetMapping("/reminder")
    public StripeReminderService.Settings reminder() {
        return reminders.get(business.id());
    }

    @PutMapping("/reminder")
    public StripeReminderService.Settings saveReminder(@RequestBody StripeReminderService.Settings body) {
        return reminders.save(business.id(), body);
    }

    @GetMapping("/balance-reminder")
    public BalanceDueReminderService.Settings balanceReminder() {
        return balances.get(business.id());
    }

    @PutMapping("/balance-reminder")
    public BalanceDueReminderService.Settings saveBalanceReminder(@RequestBody BalanceDueReminderService.Settings body) {
        return balances.save(business.id(), body);
    }

    /** The reasons written in the service are for the owner and never contain a key. */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handle(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .body(Map.of("status", e.getStatusCode().value(), "message", e.getReason() == null ? "Request failed" : e.getReason()));
    }
}
