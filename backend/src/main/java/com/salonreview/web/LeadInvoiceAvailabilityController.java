package com.salonreview.web;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.stripe.StripeInvoiceService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Lets the Messages screen know whether this business can send invoices at all, so the button is only offered where it works. */
@RestController
@RequestMapping("/api/leads")
public class LeadInvoiceAvailabilityController {

    private final StripeInvoiceService invoices;
    private final CurrentBusinessContext business;

    public LeadInvoiceAvailabilityController(StripeInvoiceService invoices, CurrentBusinessContext business) {
        this.invoices = invoices;
        this.business = business;
    }

    @GetMapping("/invoice-availability")
    public Map<String, Boolean> availability() {
        return Map.of("enabled", !"NO_KEY".equals(invoices.blocked(business.id())));
    }
}
